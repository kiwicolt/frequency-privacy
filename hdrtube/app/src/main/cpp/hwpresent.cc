// Direct presentation of decoded frames to the display hardware.
//
// The GL path uploads each frame to textures, converts YUV to RGB on the GPU
// into a half-float (8 bytes/pixel) buffer and lets the compositor scale that.
// On Tegra the GPU, the display engine and the CPU decoder share one memory
// bus, and that traffic measurably slows the decoder (it is memory-bound).
//
// This path does what a hardware video decoder does instead: the frame is
// written once, as 10-bit P010 YUV (3 bytes/pixel), into a buffer that is
// handed to SurfaceFlinger as its own layer (an ASurfaceControl child of the
// SurfaceView) with dataspace BT2020 PQ and the HDR10 metadata. The display
// hardware converts to RGB, scales and outputs HDR10.
//
// All API 29+ functions are looked up at runtime (the app supports API 24).
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/rect.h>
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <condition_variable>
#include <memory>
#include <mutex>
#include <string>

#include "hwpresent.h"

#define TAG "HdrTubeDirect"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

struct SC;   // ASurfaceControl
struct STx;  // ASurfaceTransaction
struct SSt;  // ASurfaceTransactionStats

struct XY { float x, y; };
struct Smpte2086 { XY r, g, b, white; float maxLum, minLum; };
struct Cta861 { float maxCll, maxFall; };

using OnComplete = void (*)(void*, SSt*);

struct Api {
  bool ok = false;
  bool has_frame_rate = false;
  int (*hb_allocate)(const AHardwareBuffer_Desc*, AHardwareBuffer**);
  void (*hb_release)(AHardwareBuffer*);
  void (*hb_describe)(const AHardwareBuffer*, AHardwareBuffer_Desc*);
  int (*hb_is_supported)(const AHardwareBuffer_Desc*);
  int (*hb_lock_planes)(AHardwareBuffer*, uint64_t, int32_t, const ARect*, AHardwareBuffer_Planes*);
  int (*hb_unlock)(AHardwareBuffer*, int32_t*);
  SC* (*sc_from_window)(ANativeWindow*, const char*);
  void (*sc_release)(SC*);
  STx* (*tx_create)();
  void (*tx_delete)(STx*);
  void (*tx_apply)(STx*);
  void (*tx_on_complete)(STx*, void*, OnComplete);
  int (*st_prev_release_fence)(SSt*, SC*);
  void (*tx_set_buffer)(STx*, SC*, AHardwareBuffer*, int);
  void (*tx_set_geometry)(STx*, SC*, const ARect&, const ARect&, int32_t);
  void (*tx_set_visibility)(STx*, SC*, int8_t);
  void (*tx_set_z)(STx*, SC*, int32_t);
  void (*tx_set_transparency)(STx*, SC*, int8_t);
  void (*tx_set_dataspace)(STx*, SC*, int32_t);
  void (*tx_set_smpte2086)(STx*, SC*, Smpte2086*);
  void (*tx_set_cta861)(STx*, SC*, Cta861*);
  void (*tx_reparent)(STx*, SC*, SC*);
  void (*tx_set_frame_rate)(STx*, SC*, float, int8_t);
};

const Api& api() {
  static Api a = [] {
    Api r{};
    void* lib = dlopen("libandroid.so", RTLD_NOW);
    if (!lib) return r;
    bool all = true;
    auto sym = [&](auto& fn, const char* name) {
      fn = reinterpret_cast<std::remove_reference_t<decltype(fn)>>(dlsym(lib, name));
      if (!fn) all = false;
    };
    sym(r.hb_allocate, "AHardwareBuffer_allocate");
    sym(r.hb_release, "AHardwareBuffer_release");
    sym(r.hb_describe, "AHardwareBuffer_describe");
    sym(r.hb_is_supported, "AHardwareBuffer_isSupported");
    sym(r.hb_lock_planes, "AHardwareBuffer_lockPlanes");
    sym(r.hb_unlock, "AHardwareBuffer_unlock");
    sym(r.sc_from_window, "ASurfaceControl_createFromWindow");
    sym(r.sc_release, "ASurfaceControl_release");
    sym(r.tx_create, "ASurfaceTransaction_create");
    sym(r.tx_delete, "ASurfaceTransaction_delete");
    sym(r.tx_apply, "ASurfaceTransaction_apply");
    sym(r.tx_on_complete, "ASurfaceTransaction_setOnComplete");
    sym(r.st_prev_release_fence, "ASurfaceTransactionStats_getPreviousReleaseFenceFd");
    sym(r.tx_set_buffer, "ASurfaceTransaction_setBuffer");
    sym(r.tx_set_geometry, "ASurfaceTransaction_setGeometry");
    sym(r.tx_set_visibility, "ASurfaceTransaction_setVisibility");
    sym(r.tx_set_z, "ASurfaceTransaction_setZOrder");
    sym(r.tx_set_transparency, "ASurfaceTransaction_setBufferTransparency");
    sym(r.tx_set_dataspace, "ASurfaceTransaction_setBufferDataSpace");
    sym(r.tx_set_smpte2086, "ASurfaceTransaction_setHdrMetadata_smpte2086");
    sym(r.tx_set_cta861, "ASurfaceTransaction_setHdrMetadata_cta861_3");
    sym(r.tx_reparent, "ASurfaceTransaction_reparent");
    r.ok = all;
    r.tx_set_frame_rate = reinterpret_cast<decltype(r.tx_set_frame_rate)>(
        dlsym(lib, "ASurfaceTransaction_setFrameRate"));
    r.has_frame_rate = r.tx_set_frame_rate != nullptr;
    return r;
  }();
  return a;
}

constexpr uint32_t kFormatP010 = 0x36;  // AHARDWAREBUFFER_FORMAT_YCbCr_P010
constexpr uint64_t kUsage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
                            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                            AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
constexpr int kSlots = 5;

int64_t now_ns() {
  timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

// Waits for and closes a sync fence. Returns false on timeout.
bool wait_fence(int fd, int timeout_ms) {
  if (fd < 0) return true;
  pollfd p = {fd, POLLIN, 0};
  int r;
  do r = poll(&p, 1, timeout_ms); while (r < 0 && errno == EINTR);
  close(fd);
  return r > 0;
}

// --- 10-bit planar (values in the low bits) -> P010 (values in the high bits) ---

void conv_luma(uint8_t* dst, size_t dst_stride, const uint16_t* src, int src_row, int w, int h) {
  for (int y = 0; y < h; y++) {
    const uint16_t* s = src + (size_t)y * src_row;
    uint16_t* d = reinterpret_cast<uint16_t*>(dst + (size_t)y * dst_stride);
    int x = 0;
#if defined(__ARM_NEON)
    for (; x + 32 <= w; x += 32) {
      uint16x8_t a = vld1q_u16(s + x), b = vld1q_u16(s + x + 8);
      uint16x8_t c = vld1q_u16(s + x + 16), e = vld1q_u16(s + x + 24);
      vst1q_u16(d + x, vshlq_n_u16(a, 6));
      vst1q_u16(d + x + 8, vshlq_n_u16(b, 6));
      vst1q_u16(d + x + 16, vshlq_n_u16(c, 6));
      vst1q_u16(d + x + 24, vshlq_n_u16(e, 6));
    }
#endif
    for (; x < w; x++) d[x] = (uint16_t)(s[x] << 6);
  }
}

// Chroma into an interleaved CbCr plane (pixel stride 4) or two planes (2).
void conv_chroma(uint8_t* cb, uint8_t* cr, uint32_t pixel_stride, size_t row_stride,
                 const uint16_t* u, const uint16_t* v, int src_row, int cw, int ch) {
  const bool interleaved = pixel_stride == 4 && cr == cb + 2;
  for (int y = 0; y < ch; y++) {
    const uint16_t* su = u + (size_t)y * src_row;
    const uint16_t* sv = v + (size_t)y * src_row;
    if (interleaved) {
      uint16_t* d = reinterpret_cast<uint16_t*>(cb + (size_t)y * row_stride);
      int x = 0;
#if defined(__ARM_NEON)
      for (; x + 8 <= cw; x += 8) {
        uint16x8x2_t p;
        p.val[0] = vshlq_n_u16(vld1q_u16(su + x), 6);
        p.val[1] = vshlq_n_u16(vld1q_u16(sv + x), 6);
        vst2q_u16(d + 2 * x, p);
      }
#endif
      for (; x < cw; x++) {
        d[2 * x] = (uint16_t)(su[x] << 6);
        d[2 * x + 1] = (uint16_t)(sv[x] << 6);
      }
    } else {
      uint8_t* db = cb + (size_t)y * row_stride;
      uint8_t* dr = cr + (size_t)y * row_stride;
      for (int x = 0; x < cw; x++) {
        *reinterpret_cast<uint16_t*>(db + (size_t)x * pixel_stride) = (uint16_t)(su[x] << 6);
        *reinterpret_cast<uint16_t*>(dr + (size_t)x * pixel_stride) = (uint16_t)(sv[x] << 6);
      }
    }
  }
}

struct Slot {
  AHardwareBuffer* hb = nullptr;
  int release_fence = -1;
  bool busy = false;  // owned by SurfaceFlinger
};

// Shared with transaction-complete callbacks, which can outlive the presenter.
struct State {
  std::mutex mu;
  std::condition_variable cv;
  SC* sc = nullptr;
  Slot slots[kSlots];
  int width = 0, height = 0;
  bool closed = false;

  ~State() {
    for (auto& s : slots) {
      if (s.release_fence >= 0) close(s.release_fence);
      if (s.hb) api().hb_release(s.hb);
    }
    if (sc) api().sc_release(sc);
  }
};

struct Callback {
  std::shared_ptr<State> state;
  int prev = -1;  // slot replaced by this transaction
};

void on_complete(void* ctx, SSt* stats) {
  auto* cb = static_cast<Callback*>(ctx);
  {
    std::lock_guard<std::mutex> lk(cb->state->mu);
    int fd = cb->state->sc ? api().st_prev_release_fence(stats, cb->state->sc) : -1;
    if (cb->prev >= 0) {
      Slot& s = cb->state->slots[cb->prev];
      if (s.release_fence >= 0) close(s.release_fence);
      s.release_fence = fd;
      s.busy = false;
    } else if (fd >= 0) {
      close(fd);
    }
  }
  cb->state->cv.notify_all();
  delete cb;
}

struct Presenter {
  std::shared_ptr<State> st = std::make_shared<State>();
  int last = -1;        // slot on screen (or queued)
  int dataspace = 0;
  float md[12] = {};
  bool have_md = false;
  bool shown = false;
  float frame_rate = 0;
  int64_t frames = 0, drops = 0;
  std::string info;

  bool allocate(int w, int h) {
    std::lock_guard<std::mutex> lk(st->mu);
    for (auto& s : st->slots) {
      if (s.release_fence >= 0) close(s.release_fence);
      if (s.hb) api().hb_release(s.hb);
      s = Slot();
    }
    AHardwareBuffer_Desc d = {};
    d.width = (uint32_t)w;
    d.height = (uint32_t)h;
    d.layers = 1;
    d.format = kFormatP010;
    d.usage = kUsage;
    for (auto& s : st->slots) {
      if (api().hb_allocate(&d, &s.hb) != 0) {
        LOGW("P010 %dx%d allocation failed", w, h);
        s.hb = nullptr;
        return false;
      }
    }
    st->width = w;
    st->height = h;
    last = -1;
    return true;
  }

  int free_slot() {
    std::unique_lock<std::mutex> lk(st->mu);
    // Wait briefly for SurfaceFlinger to give a buffer back.
    for (int attempt = 0; attempt < 2; attempt++) {
      for (int i = 0; i < kSlots; i++) {
        int k = (last + 1 + i) % kSlots;
        if (k < 0) k += kSlots;
        if (!st->slots[k].busy && k != last) return k;
      }
      st->cv.wait_for(lk, std::chrono::milliseconds(20));
    }
    return -1;
  }
};

}  // namespace

std::string hw_survey() {
  const Api& a = api();
  if (!a.ok) return "no API";
  struct F { uint32_t f; const char* n; } fmts[] = {
      {0x36, "P010"}, {0x2B, "RGBA1010102"}, {0x16, "RGBA_FP16"}, {0x23, "YCbCr420_888"},
      {0x32315659, "YV12"}, {0x1, "RGBA8888"}};
  struct U { uint64_t u; const char* n; } uses[] = {
      {AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, "cpu"},
      {AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY, "cpu+hwc"},
      {AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, "cpu+gpu"},
      {AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, "cpuR+gpu"},
      {AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY, "gpu+hwc"},
      {AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
           AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY, "render+hwc"}};
  std::string out;
  for (auto& f : fmts) {
    out += f.n;
    out += ":";
    for (auto& u : uses) {
      AHardwareBuffer_Desc d = {};
      d.width = 1920; d.height = 1080; d.layers = 1; d.format = f.f; d.usage = u.u;
      int sup = a.hb_is_supported(&d);
      AHardwareBuffer* hb = nullptr;
      int al = a.hb_allocate(&d, &hb);
      char lock = '-';
      if (al == 0 && hb && (u.u & AHARDWAREBUFFER_USAGE_CPU_WRITE_MASK)) {
        AHardwareBuffer_Planes pl = {};
        int r = a.hb_lock_planes(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &pl);
        lock = r == 0 ? (char)('0' + pl.planeCount) : 'x';
        if (r == 0) a.hb_unlock(hb, nullptr);
      }
      if (hb) a.hb_release(hb);
      char buf[64];
      snprintf(buf, sizeof buf, " %s=%d%c%c", u.n, sup, al == 0 ? 'A' : 'a', lock);
      out += buf;
    }
    out += "; ";
  }
  return out;
}

int hw_probe(int width, int height) {
  const Api& a = api();
  if (!a.ok) return 0;
  AHardwareBuffer_Desc d = {};
  d.width = (uint32_t)(width > 0 ? width : 1920);
  d.height = (uint32_t)(height > 0 ? height : 1080);
  d.layers = 1;
  d.format = kFormatP010;
  d.usage = kUsage;
  int r = 1;
  if (a.hb_is_supported(&d)) r |= 2;
  return r;
}

void* hw_create(ANativeWindow* window) {
  const Api& a = api();
  if (!a.ok || !window) return nullptr;
  SC* sc = a.sc_from_window(window, "HDRTube video");
  if (!sc) return nullptr;
  auto* p = new Presenter();
  p->st->sc = sc;
  return p;
}

void hw_set_frame_rate(void* handle, float fps) {
  if (handle) static_cast<Presenter*>(handle)->frame_rate = fps;
}

int hw_present(void* handle, const HwFrame& f, int view_w, int view_h, int dataspace,
               const float* md) {
  auto* p = static_cast<Presenter*>(handle);
  const Api& a = api();
  if (!p || !p->st->sc) return HW_ERROR;
  if (f.width != p->st->width || f.height != p->st->height) {
    if (!p->allocate(f.width, f.height)) return HW_ERROR;
  }
  int k = p->free_slot();
  if (k < 0) {
    p->drops++;
    return HW_DROPPED;
  }
  Slot& slot = p->st->slots[k];
  int fence;
  {
    std::lock_guard<std::mutex> lk(p->st->mu);
    fence = slot.release_fence;
    slot.release_fence = -1;
  }
  if (!wait_fence(fence, 50)) {
    p->drops++;
    return HW_DROPPED;
  }

  AHardwareBuffer_Planes planes = {};
  int r = a.hb_lock_planes(slot.hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &planes);
  if (r != 0 || planes.planeCount < 3) {
    LOGW("lockPlanes failed: %d (planes %u)", r, planes.planeCount);
    if (r == 0) a.hb_unlock(slot.hb, nullptr);
    return HW_ERROR;
  }
  if (p->info.empty()) {
    char buf[256];
    snprintf(buf, sizeof buf, "P010 %dx%d: Y stride %u, CbCr pixel stride %u row %u, Cr-Cb %td",
             f.width, f.height, planes.planes[0].rowStride, planes.planes[1].pixelStride,
             planes.planes[1].rowStride,
             (uint8_t*)planes.planes[2].data - (uint8_t*)planes.planes[1].data);
    p->info = buf;
    LOGI("%s", buf);
  }
  const int cw = (f.width + 1) / 2, ch = (f.height + 1) / 2;
  conv_luma((uint8_t*)planes.planes[0].data, planes.planes[0].rowStride,
            (const uint16_t*)f.planes[0], f.row_len[0], f.width, f.height);
  conv_chroma((uint8_t*)planes.planes[1].data, (uint8_t*)planes.planes[2].data,
              planes.planes[1].pixelStride, planes.planes[1].rowStride,
              (const uint16_t*)f.planes[1], (const uint16_t*)f.planes[2], f.row_len[1], cw, ch);
  int32_t acquire = -1;
  a.hb_unlock(slot.hb, &acquire);

  STx* t = a.tx_create();
  SC* sc = p->st->sc;
  // Letterbox into the SurfaceView (its surface is the size of the view).
  ARect src = {0, 0, f.width, f.height};
  int dw = view_w, dh = view_h;
  if ((int64_t)f.width * view_h > (int64_t)view_w * f.height) dh = (int)((int64_t)view_w * f.height / f.width);
  else dw = (int)((int64_t)view_h * f.width / f.height);
  ARect dst = {(view_w - dw) / 2, (view_h - dh) / 2, (view_w - dw) / 2 + dw, (view_h - dh) / 2 + dh};
  a.tx_set_buffer(t, sc, slot.hb, acquire);
  a.tx_set_geometry(t, sc, src, dst, 0);
  if (!p->shown) {
    a.tx_set_visibility(t, sc, 1);
    a.tx_set_z(t, sc, 1);
    a.tx_set_transparency(t, sc, 2 /* opaque */);
    if (a.has_frame_rate && p->frame_rate > 0) a.tx_set_frame_rate(t, sc, p->frame_rate, 1);
    p->shown = true;
  }
  if (dataspace != p->dataspace) {
    a.tx_set_dataspace(t, sc, dataspace);
    p->dataspace = dataspace;
  }
  if (md && (!p->have_md || memcmp(md, p->md, sizeof p->md) != 0)) {
    Smpte2086 s = {{md[0], md[1]}, {md[2], md[3]}, {md[4], md[5]}, {md[6], md[7]}, md[8], md[9]};
    a.tx_set_smpte2086(t, sc, &s);
    if (md[10] > 0) {
      Cta861 c = {md[10], md[11]};
      a.tx_set_cta861(t, sc, &c);
    }
    memcpy(p->md, md, sizeof p->md);
    p->have_md = true;
  }
  {
    std::lock_guard<std::mutex> lk(p->st->mu);
    slot.busy = true;
  }
  a.tx_on_complete(t, new Callback{p->st, p->last}, on_complete);
  a.tx_apply(t);
  a.tx_delete(t);
  p->last = k;
  p->frames++;
  return HW_OK;
}

void hw_hide(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p || !p->shown) return;
  const Api& a = api();
  STx* t = a.tx_create();
  a.tx_set_visibility(t, p->st->sc, 0);
  a.tx_apply(t);
  a.tx_delete(t);
  p->shown = false;
}

const char* hw_info(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  return p ? p->info.c_str() : "";
}

void hw_destroy(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p) return;
  const Api& a = api();
  STx* t = a.tx_create();
  a.tx_reparent(t, p->st->sc, nullptr);
  a.tx_apply(t);
  a.tx_delete(t);
  // Buffers and the surface control are freed with the last callback's reference.
  delete p;
}
