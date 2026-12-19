// Direct presentation of decoded frames to the display hardware.
//
// The GL path uploads each frame to textures, converts YUV to RGB on the GPU
// into a half-float (8 bytes/pixel) buffer and lets the compositor scale that.
// On Tegra the GPU, the display engine and the CPU decoder share one memory
// bus, and that traffic measurably slows the decoder (it is memory-bound).
//
// This path does what a hardware video decoder does instead: the frame is
// written once, as 10-bit RGB (4 bytes/pixel; this gralloc has no 10-bit
// YUV display format), into a buffer that is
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
#include <vector>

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

constexpr uint32_t kFormat = AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
// GPU sampling lets SurfaceFlinger compose the layer itself if the display
// hardware declines it; not every device allows it together with overlay.
constexpr uint64_t kUsageFull = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
                                AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                                AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
constexpr uint64_t kUsageMin = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
                               AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
// ADATASPACE_BT2020_PQ: STANDARD_BT2020 | TRANSFER_ST2084 | RANGE_FULL (RGB is full range).
constexpr int kDataspaceRgbPq = 163971072;
constexpr int kDataspaceYuvPqLimited = 298188800;

uint64_t pick_usage(int w, int h) {
  AHardwareBuffer_Desc d = {};
  d.width = (uint32_t)w; d.height = (uint32_t)h; d.layers = 1; d.format = kFormat;
  d.usage = kUsageFull;
  if (api().hb_is_supported(&d)) return kUsageFull;
  d.usage = kUsageMin;
  if (api().hb_is_supported(&d)) return kUsageMin;
  return 0;
}
constexpr int kSlots = 5;

int64_t mono_ns() {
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

// --- 10-bit YUV 4:2:0 -> RGBA 10:10:10:2 (BT.2020, PQ values unchanged) ---
//
// The Shield's gralloc has no 10-bit YUV display format, so the frame is
// converted on the CPU, with the same maths as the GL shader: bilinear chroma
// upsampling with centred siting (3:1 weights), BT.2020 non-constant-luminance
// matrix, limited or full range. Fixed point, 14 fractional bits.

struct Coeffs { int16_t ky, krv, kgu, kgv, kbu, yoff; };
// Chroma terms carry a factor 16 from the upsampling weights (hence /16).
constexpr Coeffs kLimited = {19133, 1724, 192, 668, 2200, 64};
constexpr Coeffs kFull = {16384, 1510, 168, 585, 1927, 0};
constexpr uint32_t kAlpha = 3u << 30;

inline uint32_t pack_px(int yc, int uc, int vc, const Coeffs& c) {
  auto clip = [](int v) { v = (v + (1 << 13)) >> 14; return (uint32_t)(v < 0 ? 0 : v > 1023 ? 1023 : v); };
  int yt = c.ky * yc;
  uint32_t r = clip(yt + c.krv * vc);
  uint32_t g = clip(yt - c.kgu * uc - c.kgv * vc);
  uint32_t b = clip(yt + c.kbu * uc);
  return r | (g << 10) | (b << 20) | kAlpha;
}

#if defined(__ARM_NEON)
inline uint32x4_t pack4(int16x4_t yc, int16x4_t uc, int16x4_t vc, const Coeffs& c) {
  int32x4_t yt = vmull_n_s16(yc, c.ky);
  int32x4_t r = vmlal_n_s16(yt, vc, c.krv);
  int32x4_t g = vmlsl_n_s16(vmlsl_n_s16(yt, uc, c.kgu), vc, c.kgv);
  int32x4_t b = vmlal_n_s16(yt, uc, c.kbu);
  const uint16x4_t mx = vdup_n_u16(1023);
  uint16x4_t r16 = vmin_u16(vqrshrun_n_s32(r, 14), mx);
  uint16x4_t g16 = vmin_u16(vqrshrun_n_s32(g, 14), mx);
  uint16x4_t b16 = vmin_u16(vqrshrun_n_s32(b, 14), mx);
  uint32x4_t px = vorrq_u32(vmovl_u16(r16), vshll_n_u16(g16, 10));
  px = vorrq_u32(px, vshlq_n_u32(vmovl_u16(b16), 20));
  return vorrq_u32(px, vdupq_n_u32(kAlpha));
}
#endif

// scratch: 2 * (cw + 2) samples.
void conv_rgb(uint8_t* dst, size_t dst_stride, const HwFrame& f, const Coeffs& c, uint16_t* scratch) {
  const int w = f.width, h = f.height, cw = (w + 1) / 2, ch = (h + 1) / 2;
  const auto* Y = static_cast<const uint16_t*>(f.planes[0]);
  const auto* U = static_cast<const uint16_t*>(f.planes[1]);
  const auto* V = static_cast<const uint16_t*>(f.planes[2]);
  uint16_t* cu = scratch;           // vertically interpolated chroma row, 1 sample padding each side
  uint16_t* cv = scratch + cw + 2;
  const int coff = 512 * 16;
  for (int y = 0; y < h; y++) {
    const int j = y >> 1;
    const int jn = (y & 1) ? (j + 1 < ch ? j + 1 : ch - 1) : (j > 0 ? j - 1 : 0);
    const uint16_t* u0 = U + (size_t)j * f.row_len[1];
    const uint16_t* u1 = U + (size_t)jn * f.row_len[1];
    const uint16_t* v0 = V + (size_t)j * f.row_len[2];
    const uint16_t* v1 = V + (size_t)jn * f.row_len[2];
    int k = 0;
#if defined(__ARM_NEON)
    for (; k + 8 <= cw; k += 8) {
      vst1q_u16(cu + 1 + k, vmlaq_n_u16(vld1q_u16(u1 + k), vld1q_u16(u0 + k), 3));
      vst1q_u16(cv + 1 + k, vmlaq_n_u16(vld1q_u16(v1 + k), vld1q_u16(v0 + k), 3));
    }
#endif
    for (; k < cw; k++) {
      cu[1 + k] = (uint16_t)(3 * u0[k] + u1[k]);
      cv[1 + k] = (uint16_t)(3 * v0[k] + v1[k]);
    }
    cu[0] = cu[1]; cu[cw + 1] = cu[cw];
    cv[0] = cv[1]; cv[cw + 1] = cv[cw];

    const uint16_t* yr = Y + (size_t)y * f.row_len[0];
    uint32_t* d = reinterpret_cast<uint32_t*>(dst + (size_t)y * dst_stride);
    int x = 0;
#if defined(__ARM_NEON)
    const int16x8_t yoff = vdupq_n_s16(c.yoff);
    const int16x8_t co = vdupq_n_s16((int16_t)coff);
    for (; x + 16 <= w; x += 16) {
      const int kk = x >> 1;
      uint16x8_t u_c = vld1q_u16(cu + 1 + kk), u_m = vld1q_u16(cu + kk), u_p = vld1q_u16(cu + 2 + kk);
      uint16x8_t v_c = vld1q_u16(cv + 1 + kk), v_m = vld1q_u16(cv + kk), v_p = vld1q_u16(cv + 2 + kk);
      uint16x8_t u_e = vmlaq_n_u16(u_m, u_c, 3), u_o = vmlaq_n_u16(u_p, u_c, 3);
      uint16x8_t v_e = vmlaq_n_u16(v_m, v_c, 3), v_o = vmlaq_n_u16(v_p, v_c, 3);
      uint16x8x2_t uz = vzipq_u16(u_e, u_o), vz = vzipq_u16(v_e, v_o);
      int16x8_t ua = vsubq_s16(vreinterpretq_s16_u16(uz.val[0]), co);
      int16x8_t ub = vsubq_s16(vreinterpretq_s16_u16(uz.val[1]), co);
      int16x8_t va = vsubq_s16(vreinterpretq_s16_u16(vz.val[0]), co);
      int16x8_t vb = vsubq_s16(vreinterpretq_s16_u16(vz.val[1]), co);
      int16x8_t ya = vsubq_s16(vreinterpretq_s16_u16(vld1q_u16(yr + x)), yoff);
      int16x8_t yb = vsubq_s16(vreinterpretq_s16_u16(vld1q_u16(yr + x + 8)), yoff);
      vst1q_u32(d + x, pack4(vget_low_s16(ya), vget_low_s16(ua), vget_low_s16(va), c));
      vst1q_u32(d + x + 4, pack4(vget_high_s16(ya), vget_high_s16(ua), vget_high_s16(va), c));
      vst1q_u32(d + x + 8, pack4(vget_low_s16(yb), vget_low_s16(ub), vget_low_s16(vb), c));
      vst1q_u32(d + x + 12, pack4(vget_high_s16(yb), vget_high_s16(ub), vget_high_s16(vb), c));
    }
#endif
    for (; x < w; x++) {
      const int kk = x >> 1;
      const int nb = (x & 1) ? kk + 2 : kk;  // neighbour in the padded row
      int uc = 3 * cu[1 + kk] + cu[nb] - coff;
      int vc = 3 * cv[1 + kk] + cv[nb] - coff;
      d[x] = pack_px(yr[x] - c.yoff, uc, vc, c);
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
  std::vector<uint16_t> scratch;
  // Time per step since the last hw_stats(), ns.
  int64_t t_slot = 0, t_fence = 0, t_lock = 0, t_conv = 0, t_unlock = 0, t_apply = 0, n = 0;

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
    d.format = kFormat;
    d.usage = pick_usage(w, h);
    scratch.assign(2 * ((size_t)(w + 1) / 2 + 2) + 16, 0);
    for (auto& s : st->slots) {
      if (!d.usage || api().hb_allocate(&d, &s.hb) != 0) {
        LOGW("RGBA1010102 %dx%d allocation failed", w, h);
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
  int r = 1;
  if (pick_usage((int)d.width, (int)d.height)) r |= 2;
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
  int64_t t0 = mono_ns();
  int k = p->free_slot();
  int64_t t1 = mono_ns();
  p->t_slot += t1 - t0;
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
  int64_t t2 = mono_ns();
  p->t_fence += t2 - t1;

  AHardwareBuffer_Planes planes = {};
  int r = a.hb_lock_planes(slot.hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &planes);
  if (r != 0 || planes.planeCount < 1) {
    LOGW("lockPlanes failed: %d (planes %u)", r, planes.planeCount);
    if (r == 0) a.hb_unlock(slot.hb, nullptr);
    return HW_ERROR;
  }
  if (p->info.empty()) {
    char buf[160];
    snprintf(buf, sizeof buf, "RGBA1010102 %dx%d, row stride %u bytes", f.width, f.height,
             planes.planes[0].rowStride);
    p->info = buf;
    LOGI("%s", buf);
  }
  int64_t t3 = mono_ns();
  p->t_lock += t3 - t2;
  // The caller passes the YUV dataspace: its range picks the coefficients.
  const bool limited = dataspace == kDataspaceYuvPqLimited;
  conv_rgb((uint8_t*)planes.planes[0].data, planes.planes[0].rowStride, f,
           limited ? kLimited : kFull, p->scratch.data());
  dataspace = kDataspaceRgbPq;
  int64_t t4 = mono_ns();
  p->t_conv += t4 - t3;
  int32_t acquire = -1;
  a.hb_unlock(slot.hb, &acquire);
  int64_t t5 = mono_ns();
  p->t_unlock += t5 - t4;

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
  p->t_apply += mono_ns() - t5;
  p->n++;
  return HW_OK;
}

std::string hw_stats(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p || !p->n) return "";
  char buf[200];
  const double n = (double)p->n * 1e6;
  snprintf(buf, sizeof buf, "direct ms/frame: slot %.2f fence %.2f lock %.2f convert %.2f unlock %.2f apply %.2f (%lld frames, %lld dropped)",
           p->t_slot / n, p->t_fence / n, p->t_lock / n, p->t_conv / n, p->t_unlock / n, p->t_apply / n,
           (long long)p->n, (long long)p->drops);
  p->t_slot = p->t_fence = p->t_lock = p->t_conv = p->t_unlock = p->t_apply = p->n = 0;
  return buf;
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
