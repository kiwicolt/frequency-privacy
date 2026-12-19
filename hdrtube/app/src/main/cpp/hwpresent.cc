// 10-bit HDR output without a 10-bit EGL config.
//
// The plain GL path renders each frame into the SurfaceView's window through
// EGL. Tegra's EGL has no 10-bit window config, so for HDR that surface is
// half float (8 bytes/pixel), and the GPU, the display engine and the CPU
// decoder share one memory bus; the decoder is memory-bound and measurably
// slows down under that traffic.
//
// Here the app does what EGL does internally, with a format EGL won't offer:
// it connects to the SurfaceView's window as its producer, asks for
// RGBA 10:10:10:2 buffers (4 bytes/pixel) with dataspace BT2020 PQ and HDR10
// metadata, dequeues each buffer, renders the same shader output into it
// through an EGLImage-backed framebuffer, and queues it. SurfaceFlinger and
// the display hardware then see exactly what an EGL BT2020_PQ window gives
// them, at half the size.
//
// (ASurfaceControl would be the public way to show such buffers, but on
// Android 11 ASurfaceTransaction_setBufferDataSpace rejects BT2020_PQ on every
// device: its HDR-support check is inverted. The buffer dataspace on a window
// has no such check.)
//
// The window calls are the LL-NDK ones exported by libnativewindow plus
// perform() for connecting, through the ANativeWindow struct, whose layout is
// frozen ABI (system/window.h) and is checked by magic and size before use.
// Everything runs on the app's GL thread with its EGL context current.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <dlfcn.h>
#include <errno.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <string>
#include <type_traits>

#include "hwpresent.h"

#define TAG "HdrTubeDirect"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

// --- system/window.h (frozen ABI) ---
struct NativeBase {
  int magic;
  int version;
  void* reserved[4];
  void (*incRef)(NativeBase*);
  void (*decRef)(NativeBase*);
};
struct WindowBuffer;  // ANativeWindowBuffer
struct Window {
  NativeBase common;
  const uint32_t flags;
  const int minSwapInterval;
  const int maxSwapInterval;
  const float xdpi;
  const float ydpi;
  intptr_t oem[4];
  int (*setSwapInterval)(Window*, int);
  int (*dequeueBuffer_DEPRECATED)(Window*, WindowBuffer**);
  int (*lockBuffer_DEPRECATED)(Window*, WindowBuffer*);
  int (*queueBuffer_DEPRECATED)(Window*, WindowBuffer*);
  int (*query)(const Window*, int, int*);
  int (*perform)(Window*, int, ...);
  int (*cancelBuffer_DEPRECATED)(Window*, WindowBuffer*);
  int (*dequeueBuffer)(Window*, WindowBuffer**, int*);
  int (*queueBuffer)(Window*, WindowBuffer*, int);
  int (*cancelBuffer)(Window*, WindowBuffer*, int);
};
constexpr int kWindowMagic = ('_' << 24) | ('w' << 16) | ('n' << 8) | 'd';
constexpr int NATIVE_WINDOW_SET_SCALING_MODE = 10;
constexpr int NATIVE_WINDOW_API_CONNECT = 13;
constexpr int NATIVE_WINDOW_API_DISCONNECT = 14;
constexpr int NATIVE_WINDOW_SET_BUFFERS_DATASPACE = 19;
constexpr int NATIVE_WINDOW_SET_BUFFERS_SMPTE2086_METADATA = 32;
constexpr int NATIVE_WINDOW_SET_BUFFERS_CTA861_3_METADATA = 33;
constexpr int NATIVE_WINDOW_API_EGL = 1;
constexpr int NATIVE_WINDOW_SCALING_MODE_SCALE_TO_WINDOW = 1;

struct XY { float x, y; };
struct Smpte2086 { XY r, g, b, white; float maxLum, minLum; };  // android_smpte2086_metadata
struct Cta861 { float maxCll, maxFall; };                     // android_cta861_3_metadata

struct Api {
  bool ok = false;
  int (*hb_is_supported)(const AHardwareBuffer_Desc*);
  int (*win_dequeue)(ANativeWindow*, WindowBuffer**, int*);
  int (*win_queue)(ANativeWindow*, WindowBuffer*, int);
  int (*win_cancel)(ANativeWindow*, WindowBuffer*, int);
  int (*win_set_usage)(ANativeWindow*, uint64_t);
  int32_t (*win_set_frame_rate)(ANativeWindow*, float, int8_t);  // API 30, optional
  PFNEGLCREATEIMAGEKHRPROC egl_create_image;
  PFNEGLDESTROYIMAGEKHRPROC egl_destroy_image;
  PFNGLEGLIMAGETARGETTEXTURE2DOESPROC gl_image_target;
};

const Api& api() {
  static Api a = [] {
    Api r{};
    void* lib = dlopen("libnativewindow.so", RTLD_NOW);
    if (!lib) lib = dlopen("libandroid.so", RTLD_NOW);
    if (!lib) return r;
    bool all = true;
    auto sym = [&](auto& fn, const char* name) {
      fn = reinterpret_cast<std::remove_reference_t<decltype(fn)>>(dlsym(lib, name));
      if (!fn) all = false;
    };
    sym(r.hb_is_supported, "AHardwareBuffer_isSupported");
    sym(r.win_dequeue, "ANativeWindow_dequeueBuffer");
    sym(r.win_queue, "ANativeWindow_queueBuffer");
    sym(r.win_cancel, "ANativeWindow_cancelBuffer");
    sym(r.win_set_usage, "ANativeWindow_setUsage");
    r.win_set_frame_rate = reinterpret_cast<decltype(r.win_set_frame_rate)>(dlsym(lib, "ANativeWindow_setFrameRate"));
    r.egl_create_image = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
    r.egl_destroy_image = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
    r.gl_image_target = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
        eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    r.ok = all && r.egl_create_image && r.egl_destroy_image && r.gl_image_target;
    if (!r.ok) LOGW("window/EGL entry points missing");
    return r;
  }();
  return a;
}

constexpr int32_t kFormat = AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
constexpr uint64_t kUsage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                            AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
// HAL_DATASPACE_BT2020_PQ: STANDARD_BT2020 | TRANSFER_ST2084 | RANGE_FULL.
constexpr int kDataspaceBt2020Pq = 163971072;
constexpr int kMaxTargets = 8;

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

// A window buffer as a GL render target.
struct Target {
  WindowBuffer* buffer = nullptr;
  EGLImageKHR image = EGL_NO_IMAGE_KHR;
  GLuint tex = 0, fbo = 0;
};

struct Presenter {
  ANativeWindow* window = nullptr;
  Window* win = nullptr;  // the same object, through its struct
  EGLDisplay display = EGL_NO_DISPLAY;
  Target targets[kMaxTargets];
  int width = 0, height = 0;
  WindowBuffer* current = nullptr;  // dequeued, being drawn
  float md[12] = {};
  bool have_md = false;
  int64_t drops = 0;
  // Time per step since the last hw_stats(), ns.
  int64_t t_dequeue = 0, t_render = 0, t_queue = 0, n = 0, t_begin = 0;

  void free_targets() {
    for (auto& t : targets) {
      if (t.fbo) glDeleteFramebuffers(1, &t.fbo);
      if (t.tex) glDeleteTextures(1, &t.tex);
      if (t.image != EGL_NO_IMAGE_KHR) api().egl_destroy_image(display, t.image);
      t = Target();
    }
  }

  Target* target_for(WindowBuffer* b) {
    for (auto& t : targets)
      if (t.buffer == b) return &t;
    Target* t = nullptr;
    for (auto& c : targets)
      if (!c.buffer) { t = &c; break; }
    if (!t) {  // the window reallocated its buffers: start over
      free_targets();
      t = &targets[0];
    }
    const Api& a = api();
    display = eglGetCurrentDisplay();
    const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    t->image = a.egl_create_image(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID,
                                  reinterpret_cast<EGLClientBuffer>(b), attrs);
    if (t->image == EGL_NO_IMAGE_KHR) {
      LOGW("eglCreateImageKHR failed: 0x%x", eglGetError());
      return nullptr;
    }
    // Don't disturb the caller's texture bindings (the frame's planes are
    // bound on units 0-2, and the active unit is one of them).
    GLint prev_tex = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prev_tex);
    glGenTextures(1, &t->tex);
    glBindTexture(GL_TEXTURE_2D, t->tex);
    a.gl_image_target(GL_TEXTURE_2D, (GLeglImageOES)t->image);
    glBindTexture(GL_TEXTURE_2D, (GLuint)prev_tex);
    glGenFramebuffers(1, &t->fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t->tex, 0);
    GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    t->buffer = b;  // freed with the others even if unusable
    if (status != GL_FRAMEBUFFER_COMPLETE) {
      LOGW("window buffer not renderable: 0x%x", status);
      glBindFramebuffer(GL_FRAMEBUFFER, 0);
      return nullptr;
    }
    return t;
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
  auto* w = reinterpret_cast<Window*>(window);
  if (w->common.magic != kWindowMagic || w->common.version != (int)sizeof(Window) || !w->perform) {
    LOGW("unexpected ANativeWindow layout (magic %x, size %d)", w->common.magic, w->common.version);
    return nullptr;
  }
  int r = w->perform(w, NATIVE_WINDOW_API_CONNECT, NATIVE_WINDOW_API_EGL);
  if (r != 0) {
    LOGW("window connect failed: %d", r);
    return nullptr;
  }
  ANativeWindow_acquire(window);
  auto* p = new Presenter();
  p->window = window;
  p->win = w;
  bool ok = a.win_set_usage(window, kUsage) == 0 &&
            w->perform(w, NATIVE_WINDOW_SET_BUFFERS_DATASPACE, kDataspaceBt2020Pq) == 0;
  w->perform(w, NATIVE_WINDOW_SET_SCALING_MODE, NATIVE_WINDOW_SCALING_MODE_SCALE_TO_WINDOW);
  if (!ok) {
    LOGW("window setup failed");
    hw_destroy(p);
    return nullptr;
  }
  return p;
}

void hw_set_frame_rate(void* handle, float fps) {
  auto* p = static_cast<Presenter*>(handle);
  if (p && fps > 0 && api().win_set_frame_rate) api().win_set_frame_rate(p->window, fps, 1);
}

int hw_begin(void* handle, int width, int height) {
  auto* p = static_cast<Presenter*>(handle);
  const Api& a = api();
  if (!p || p->current) return HW_ERROR;
  if (width != p->width || height != p->height) {
    if (ANativeWindow_setBuffersGeometry(p->window, width, height, kFormat) != 0) {
      LOGW("setBuffersGeometry %dx%d failed", width, height);
      return HW_ERROR;
    }
    p->width = width;
    p->height = height;
    LOGI("RGBA1010102 %dx%d BT2020_PQ window buffers", width, height);
  }
  int64_t t0 = mono_ns();
  WindowBuffer* b = nullptr;
  int fence = -1;
  int r = a.win_dequeue(p->window, &b, &fence);
  if (r != 0 || !b) {
    LOGW("dequeueBuffer failed: %d", r);
    return HW_ERROR;
  }
  if (!wait_fence(fence, 100)) {
    a.win_cancel(p->window, b, -1);
    p->drops++;
    return HW_DROPPED;
  }
  int64_t t1 = mono_ns();
  p->t_dequeue += t1 - t0;
  Target* t = p->target_for(b);
  if (!t) {
    a.win_cancel(p->window, b, -1);
    return HW_ERROR;
  }
  p->current = b;
  p->t_begin = t1;
  glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
  glViewport(0, 0, width, height);
  return HW_OK;
}

int hw_end(void* handle, const float* md) {
  auto* p = static_cast<Presenter*>(handle);
  const Api& a = api();
  if (!p || !p->current) return HW_ERROR;
  WindowBuffer* b = p->current;
  p->current = nullptr;
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  // No native fence sync on this driver: wait for the GPU here (~1-3 ms).
  glFinish();
  int64_t t1 = mono_ns();
  p->t_render += t1 - p->t_begin;
  if (md && (!p->have_md || memcmp(md, p->md, sizeof p->md) != 0)) {
    Smpte2086 s = {{md[0], md[1]}, {md[2], md[3]}, {md[4], md[5]}, {md[6], md[7]}, md[8], md[9]};
    p->win->perform(p->win, NATIVE_WINDOW_SET_BUFFERS_SMPTE2086_METADATA, &s);
    if (md[10] > 0) {
      Cta861 c = {md[10], md[11]};
      p->win->perform(p->win, NATIVE_WINDOW_SET_BUFFERS_CTA861_3_METADATA, &c);
    }
    memcpy(p->md, md, sizeof p->md);
    p->have_md = true;
  }
  int r = a.win_queue(p->window, b, -1);
  p->t_queue += mono_ns() - t1;
  p->n++;
  if (r != 0) {
    LOGW("queueBuffer failed: %d", r);
    return HW_ERROR;
  }
  return HW_OK;
}

std::string hw_stats(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p || !p->n) return "";
  char buf[200];
  const double n = (double)p->n * 1e6;
  snprintf(buf, sizeof buf, "direct ms/frame: dequeue %.2f, render %.2f, queue %.2f (%lld frames, %lld dropped)",
           p->t_dequeue / n, p->t_render / n, p->t_queue / n, (long long)p->n, (long long)p->drops);
  p->t_dequeue = p->t_render = p->t_queue = p->n = 0;
  return buf;
}

void hw_destroy(void* handle) {
  auto* p = static_cast<Presenter*>(handle);
  if (!p) return;
  if (p->current) api().win_cancel(p->window, p->current, -1);
  if (eglGetCurrentContext() != EGL_NO_CONTEXT) p->free_targets();
  // Let EGL (the GL fallback) or a new presenter connect afterwards.
  p->win->perform(p->win, NATIVE_WINDOW_API_DISCONNECT, NATIVE_WINDOW_API_EGL);
  ANativeWindow_release(p->window);
  delete p;
}
