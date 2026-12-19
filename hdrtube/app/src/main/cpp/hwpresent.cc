// Direct presentation of rendered frames to the display hardware.
//
// The plain GL path renders each frame into the SurfaceView's window buffer.
// Tegra's EGL has no 10-bit window format, so for HDR that buffer is half
// float (8 bytes/pixel), and the GPU, the display engine and the CPU decoder
// all share one memory bus; the decoder is memory-bound and measurably slows
// down under that traffic.
//
// Here the GPU renders the same shader output into 10-bit RGB buffers
// (RGBA 10:10:10:2, 4 bytes/pixel) allocated as AHardwareBuffers, which are
// handed to SurfaceFlinger as their own layer: an ASurfaceControl child of the
// SurfaceView with dataspace BT2020 PQ and the HDR10 metadata. The display
// hardware scales the layer and outputs HDR10. (The Shield's gralloc has no
// 10-bit YUV display format; converting to RGB on the CPU instead measured
// 8 ms per 1080p frame on its Cortex-A57, so the GPU keeps that job.)
//
// The API 29+ functions are looked up at runtime (the app supports API 24).
// All calls except the transaction callback run on the app's GL thread with
// its EGL context current.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/rect.h>
#include <dlfcn.h>
#include <errno.h>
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
  int (*hb_allocate)(const AHardwareBuffer_Desc*, AHardwareBuffer**);
  void (*hb_release)(AHardwareBuffer*);
  int (*hb_is_supported)(const AHardwareBuffer_Desc*);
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
  void (*tx_set_frame_rate)(STx*, SC*, float, int8_t);  // API 30, optional
  // EGL / GL extensions
  EGLClientBuffer (*egl_client_buffer)(const AHardwareBuffer*);
  PFNEGLCREATEIMAGEKHRPROC egl_create_image;
  PFNEGLDESTROYIMAGEKHRPROC egl_destroy_image;
  PFNGLEGLIMAGETARGETTEXTURE2DOESPROC gl_image_target;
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
    sym(r.hb_is_supported, "AHardwareBuffer_isSupported");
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
    r.tx_set_frame_rate = reinterpret_cast<decltype(r.tx_set_frame_rate)>(
        dlsym(lib, "ASurfaceTransaction_setFrameRate"));
    r.egl_client_buffer = reinterpret_cast<decltype(r.egl_client_buffer)>(
        eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    r.egl_create_image = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
    r.egl_destroy_image = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
    r.gl_image_target = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
        eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    r.ok = all && r.egl_client_buffer && r.egl_create_image && r.egl_destroy_image && r.gl_image_target;
    return r;
  }();
  return a;
}

constexpr uint32_t kFormat = AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
constexpr uint64_t kUsage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                            AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
// ADATASPACE_BT2020_PQ: STANDARD_BT2020 | TRANSFER_ST2084 | RANGE_FULL.
constexpr int kDataspaceRgbPq = 163971072;
constexpr int kSlots = 4;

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
    int fd = api().st_prev_release_fence(stats, cb->state->sc);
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

// GL side of a slot: the buffer as a render target.
struct Target {
  EGLImageKHR image = EGL_NO_IMAGE_KHR;
  GLuint tex = 0, fbo = 0;
};

struct Presenter {
  std::shared_ptr<State> st = std::make_shared<State>();
  Target targets[kSlots];
  EGLDisplay display = EGL_NO_DISPLAY;
  int width = 0, height = 0;
  int last = -1;   // slot on screen (or queued)
  int pending = -1;  // slot being rendered (between begin and end)
  bool dataspace_set = false;
  float md[12] = {};
  bool have_md = false;
  bool shown = false;
  float frame_rate = 0;
  int64_t frames = 0, drops = 0;
  // Time per step since the last hw_stats(), ns.
  int64_t t_wait = 0, t_render = 0, t_submit = 0, n = 0, t_begin = 0, t_end_start = 0;

  void free_targets() {
    for (auto& t : targets) {
      if (t.fbo) glDeleteFramebuffers(1, &t.fbo);
      if (t.tex) glDeleteTextures(1, &t.tex);
      if (t.image != EGL_NO_IMAGE_KHR) api().egl_destroy_image(display, t.image);
      t = Target();
    }
  }

  bool allocate(int w, int h) {
    const Api& a = api();
    free_targets();
    {
      std::lock_guard<std::mutex> lk(st->mu);
      for (auto& s : st->slots) {
        if (s.release_fence >= 0) close(s.release_fence);
        if (s.hb) a.hb_release(s.hb);
        s = Slot();
      }
    }
    width = height = 0;
    display = eglGetCurrentDisplay();
    AHardwareBuffer_Desc d = {};
    d.width = (uint32_t)w;
    d.height = (uint32_t)h;
    d.layers = 1;
    d.format = kFormat;
    d.usage = kUsage;
    for (int i = 0; i < kSlots; i++) {
      Slot& s = st->slots[i];
      if (a.hb_allocate(&d, &s.hb) != 0) {
        LOGW("RGBA1010102 %dx%d allocation failed", w, h);
        s.hb = nullptr;
        return false;
      }
      Target& t = targets[i];
      const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
      t.image = a.egl_create_image(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID,
                                   a.egl_client_buffer(s.hb), attrs);
      if (t.image == EGL_NO_IMAGE_KHR) {
        LOGW("eglCreateImageKHR failed: 0x%x", eglGetError());
        return false;
      }
      glGenTextures(1, &t.tex);
      glBindTexture(GL_TEXTURE_2D, t.tex);
      a.gl_image_target(GL_TEXTURE_2D, (GLeglImageOES)t.image);
      glGenFramebuffers(1, &t.fbo);
      glBindFramebuffer(GL_FRAMEBUFFER, t.fbo);
      glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t.tex, 0);
      GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
      glBindFramebuffer(GL_FRAMEBUFFER, 0);
      if (status != GL_FRAMEBUFFER_COMPLETE) {
        LOGW("render target incomplete: 0x%x", status);
        return false;
      }
    }
    width = w;
    height = h;
    last = -1;
    LOGI("RGBA1010102 %dx%d render targets ready", w, h);
    return true;
  }

  // A slot SurfaceFlinger has given back, after its release fence; -1 if none soon.
  int acquire_slot() {
    int k = -1, fence = -1;
    {
      std::unique_lock<std::mutex> lk(st->mu);
      for (int attempt = 0; attempt < 2 && k < 0; attempt++) {
        for (int i = 1; i <= kSlots; i++) {
          int c = ((last < 0 ? 0 : last) + i) % kSlots;
          if (!st->slots[c].busy && c != last) { k = c; break; }
        }
        if (k < 0) st->cv.wait_for(lk, std::chrono::milliseconds(20));
      }
      if (k < 0) return -1;
      fence = st->slots[k].release_fence;
      st->slots[k].release_fence = -1;
    }
    return wait_fence(fence, 50) ? k : -1;
  }
};

}  // namespace

int hw_probe(int width, int height) {
  const Api& a = api();
  if (!a.ok) return 0;
  AHardwareBuffer_Desc d = {};
  d.width = (uint32_t)(width > 0 ? width : 1920);
  d.height = (uint32_t)(height > 0 ? height : 1080);
  d.layers = 1;
  d.format = kFormat;
  d.usage = kUsage;
  return a.hb_is_supported(&d) ? 3 : 1;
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

int hw_begin(void* handle, int width, int height) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p || !p->st->sc) return HW_ERROR;
  if ((width != p->width || height != p->height) && !p->allocate(width, height)) return HW_ERROR;
  int64_t t0 = mono_ns();
  int k = p->acquire_slot();
  int64_t t1 = mono_ns();
  p->t_wait += t1 - t0;
  if (k < 0) {
    p->drops++;
    return HW_DROPPED;
  }
  p->pending = k;
  p->t_begin = t1;
  glBindFramebuffer(GL_FRAMEBUFFER, p->targets[k].fbo);
  glViewport(0, 0, width, height);
  return HW_OK;
}

int hw_end(void* handle, int view_w, int view_h, const float* md) {
  auto* p = static_cast<Presenter*>(handle);
  const Api& a = api();
  if (!p || p->pending < 0) return HW_ERROR;
  const int k = p->pending;
  p->pending = -1;
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  int64_t t0 = mono_ns();
  // No native fence sync on this driver: wait for the GPU here. The render
  // thread does nothing else meanwhile, and it is ~1-2 ms of GPU time.
  glFinish();
  int64_t t1 = mono_ns();
  p->t_render += t1 - p->t_begin;

  STx* t = a.tx_create();
  SC* sc = p->st->sc;
  // Letterbox into the SurfaceView (its surface is the size of the view).
  ARect src = {0, 0, p->width, p->height};
  int dw = view_w, dh = view_h;
  if ((int64_t)p->width * view_h > (int64_t)view_w * p->height) dh = (int)((int64_t)view_w * p->height / p->width);
  else dw = (int)((int64_t)view_h * p->width / p->height);
  ARect dst = {(view_w - dw) / 2, (view_h - dh) / 2, (view_w - dw) / 2 + dw, (view_h - dh) / 2 + dh};
  a.tx_set_buffer(t, sc, p->st->slots[k].hb, -1);
  a.tx_set_geometry(t, sc, src, dst, 0);
  if (!p->shown) {
    a.tx_set_visibility(t, sc, 1);
    a.tx_set_z(t, sc, 1);
    a.tx_set_transparency(t, sc, 2 /* opaque */);
    if (a.tx_set_frame_rate && p->frame_rate > 0) a.tx_set_frame_rate(t, sc, p->frame_rate, 1);
    p->shown = true;
  }
  if (!p->dataspace_set) {
    a.tx_set_dataspace(t, sc, kDataspaceRgbPq);
    p->dataspace_set = true;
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
    p->st->slots[k].busy = true;
  }
  a.tx_on_complete(t, new Callback{p->st, p->last}, on_complete);
  a.tx_apply(t);
  a.tx_delete(t);
  p->last = k;
  p->frames++;
  p->t_submit += mono_ns() - t1;
  p->n++;
  return HW_OK;
}

std::string hw_stats(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p || !p->n) return "";
  char buf[200];
  const double n = (double)p->n * 1e6;
  snprintf(buf, sizeof buf, "direct ms/frame: wait %.2f, render %.2f, submit %.2f (%lld frames, %lld dropped)",
           p->t_wait / n, p->t_render / n, p->t_submit / n, (long long)p->n, (long long)p->drops);
  p->t_wait = p->t_render = p->t_submit = p->n = 0;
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

void hw_destroy(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p) return;
  const Api& a = api();
  STx* t = a.tx_create();
  a.tx_reparent(t, p->st->sc, nullptr);
  a.tx_apply(t);
  a.tx_delete(t);
  if (eglGetCurrentContext() != EGL_NO_CONTEXT) p->free_targets();
  // Buffers and the surface control are freed with the last callback's reference.
  delete p;
}
