// JNI bridge between app.hdrtube.decoder.NativeDecoder and softdec.
//
// Playback path (zero-copy): nReceiveHeld() keeps the decoder's picture alive
// and returns a handle; the GL thread uploads straight from the decoder's
// memory with nUploadHeld() and the handle is freed with nReleaseHeld(). 10-bit
// pictures (all YouTube HDR) are uploaded as-is; 8- and 12-bit ones are first
// converted to 16-bit samples holding 10-bit values, so the shader sees one
// layout. nReceive() (copy into a VideoDecoderOutputBuffer) remains for tests.
#include <GLES3/gl3.h>
#include <android/log.h>
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include <mutex>

#include <android/native_window_jni.h>

#include "hwpresent.h"
#include "softdec.h"

#define TAG "HdrTubeNative"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

jmethodID g_init_for_yuv_frame;
jfieldID g_data_field;
std::mutex g_error_mutex;
char g_open_error[256];

// Must match NativeDecoder.META_* in Kotlin.
enum {
  META_WIDTH = 0,
  META_HEIGHT,
  META_BIT_DEPTH,
  META_PRIMARIES,
  META_TRANSFER,
  META_MATRIX,
  META_FULL_RANGE,
  META_HAS_MDCV,
  META_MDCV_RX, META_MDCV_RY, META_MDCV_GX, META_MDCV_GY, META_MDCV_BX, META_MDCV_BY,
  META_MDCV_WX, META_MDCV_WY,
  META_MDCV_MAX_LUM, META_MDCV_MIN_LUM,
  META_HAS_CLL, META_MAX_CLL, META_MAX_FALL,
  META_COUNT
};

void fill_meta(JNIEnv* env, jintArray meta_array, const SdPicture& pic) {
  jint m[META_COUNT] = {0};
  m[META_WIDTH] = pic.width;
  m[META_HEIGHT] = pic.height;
  m[META_BIT_DEPTH] = pic.bit_depth;
  m[META_PRIMARIES] = pic.primaries;
  m[META_TRANSFER] = pic.transfer;
  m[META_MATRIX] = pic.matrix;
  m[META_FULL_RANGE] = pic.full_range;
  m[META_HAS_MDCV] = pic.hdr.has_mdcv;
  m[META_MDCV_RX] = pic.hdr.primaries[0][0];
  m[META_MDCV_RY] = pic.hdr.primaries[0][1];
  m[META_MDCV_GX] = pic.hdr.primaries[1][0];
  m[META_MDCV_GY] = pic.hdr.primaries[1][1];
  m[META_MDCV_BX] = pic.hdr.primaries[2][0];
  m[META_MDCV_BY] = pic.hdr.primaries[2][1];
  m[META_MDCV_WX] = pic.hdr.white_point[0];
  m[META_MDCV_WY] = pic.hdr.white_point[1];
  m[META_MDCV_MAX_LUM] = pic.hdr.max_luminance;
  m[META_MDCV_MIN_LUM] = pic.hdr.min_luminance;
  m[META_HAS_CLL] = pic.hdr.has_cll;
  m[META_MAX_CLL] = pic.hdr.max_cll;
  m[META_MAX_FALL] = pic.hdr.max_fall;
  env->SetIntArrayRegion(meta_array, 0, META_COUNT, m);
}

// A decoded picture kept alive for the renderer.
struct Held {
  SdPicture* pic = nullptr;    // detached decoder picture (owns the samples)
  uint16_t* owned = nullptr;   // converted samples when the input isn't 10-bit
  const void* planes[3] = {};
  int row_len[3] = {};         // in samples
  int width = 0, height = 0;
};

void free_held(Held* held) {
  if (!held) return;
  sd_free_detached(held->pic);
  free(held->owned);
  delete held;
}

inline SdDecoder* ctx(jlong h) { return reinterpret_cast<SdDecoder*>(h); }

// Copies one plane into 16-bit samples, normalised to 10 bits.
void copy_plane(uint8_t* dst, int dst_stride, const uint8_t* src, ptrdiff_t src_stride,
                int width, int height, int bit_depth) {
  for (int y = 0; y < height; y++) {
    const uint8_t* s = src + y * src_stride;
    uint16_t* d = reinterpret_cast<uint16_t*>(dst + (size_t)y * dst_stride);
    if (bit_depth == 10) {
      memcpy(d, s, (size_t)width * 2);
    } else if (bit_depth == 8) {
      for (int x = 0; x < width; x++) d[x] = (uint16_t)(s[x] << 2);
    } else {  // 12
      const uint16_t* s16 = reinterpret_cast<const uint16_t*>(s);
      for (int x = 0; x < width; x++) d[x] = (uint16_t)(s16[x] >> 2);
    }
  }
}

}  // namespace

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
  JNIEnv* env;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return -1;
  jclass cls = env->FindClass("androidx/media3/decoder/VideoDecoderOutputBuffer");
  if (!cls) return -1;
  g_init_for_yuv_frame = env->GetMethodID(cls, "initForYuvFrame", "(IIIII)Z");
  g_data_field = env->GetFieldID(cls, "data", "Ljava/nio/ByteBuffer;");
  if (!g_init_for_yuv_frame || !g_data_field) return -1;
  return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL Java_app_hdrtube_decoder_NativeDecoder_nOpen(
    JNIEnv* env, jclass, jint codec, jint threads, jint max_frame_delay, jboolean film_grain,
    jint skip_filters, jstring helper_path) {
  const char* helper = helper_path ? env->GetStringUTFChars(helper_path, nullptr) : nullptr;
  SdOptions o = {threads, max_frame_delay, film_grain ? 1 : 0, skip_filters, helper};
  char err[256] = {0};
  SdDecoder* d = sd_open(codec, &o, err, sizeof(err));
  if (helper) env->ReleaseStringUTFChars(helper_path, helper);
  if (!d) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    snprintf(g_open_error, sizeof(g_open_error), "%s", err);
    LOGE("open failed: %s", err);
  }
  return reinterpret_cast<jlong>(d);
}

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nOpenError(JNIEnv* env, jclass) {
  std::lock_guard<std::mutex> lock(g_error_mutex);
  return env->NewStringUTF(g_open_error);
}

JNIEXPORT jint JNICALL Java_app_hdrtube_decoder_NativeDecoder_nSend(
    JNIEnv* env, jclass, jlong h, jobject buffer, jint offset, jint size, jlong pts) {
  auto* data = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
  if (!data) return SD_ERROR;
  return sd_send(ctx(h), data + offset, (size_t)size, pts);
}

JNIEXPORT jint JNICALL Java_app_hdrtube_decoder_NativeDecoder_nDrain(JNIEnv*, jclass, jlong h) {
  return sd_drain(ctx(h));
}

// Returns SD_OK and fills outputBuffer/meta/ptsOut, or SD_AGAIN / SD_EOF /
// SD_ERROR. Returns -2 when the picture layout is unsupported (not 4:2:0).
JNIEXPORT jint JNICALL Java_app_hdrtube_decoder_NativeDecoder_nReceive(
    JNIEnv* env, jclass, jlong h, jobject output, jintArray meta_array, jlongArray pts_out) {
  SdDecoder* d = ctx(h);
  SdPicture pic;
  int r = sd_receive(d, &pic);
  if (r != SD_OK) return r;
  if (!pic.chroma_420) {
    sd_release_picture(d, &pic);
    return -2;
  }

  const int w = pic.width, h2 = pic.height;
  const int cw = (w + 1) / 2, ch = (h2 + 1) / 2;
  const int y_stride = ((w * 2) + 63) & ~63;
  const int uv_stride = ((cw * 2) + 63) & ~63;
  // colorspace 3 == VideoDecoderOutputBuffer.COLORSPACE_BT2020
  jboolean ok = env->CallBooleanMethod(output, g_init_for_yuv_frame, w, h2, y_stride, uv_stride,
                                       pic.matrix == SD_MTX_BT2020_NCL ? 3 : 0);
  if (env->ExceptionCheck() || !ok) {
    sd_release_picture(d, &pic);
    return SD_ERROR;
  }
  jobject data_buf = env->GetObjectField(output, g_data_field);
  auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(data_buf));
  env->DeleteLocalRef(data_buf);
  if (!dst) {
    sd_release_picture(d, &pic);
    return SD_ERROR;
  }
  copy_plane(dst, y_stride, pic.planes[0], pic.strides[0], w, h2, pic.bit_depth);
  uint8_t* u = dst + (size_t)y_stride * h2;
  uint8_t* v = u + (size_t)uv_stride * ch;
  copy_plane(u, uv_stride, pic.planes[1], pic.strides[1], cw, ch, pic.bit_depth);
  copy_plane(v, uv_stride, pic.planes[2], pic.strides[2], cw, ch, pic.bit_depth);

  fill_meta(env, meta_array, pic);
  jlong pts = pic.pts;
  env->SetLongArrayRegion(pts_out, 0, 1, &pts);
  sd_release_picture(d, &pic);
  return SD_OK;
}

// Like nReceive, but keeps the picture instead of copying it. On SD_OK,
// handle_out[0] holds a handle for nUploadHeld/nCopyHeld/nReleaseHeld.
JNIEXPORT jint JNICALL Java_app_hdrtube_decoder_NativeDecoder_nReceiveHeld(
    JNIEnv* env, jclass, jlong h, jintArray meta_array, jlongArray pts_out, jlongArray handle_out) {
  SdDecoder* d = ctx(h);
  SdPicture pic;
  int r = sd_receive(d, &pic);
  if (r != SD_OK) return r;
  if (!pic.chroma_420) {
    sd_release_picture(d, &pic);
    return -2;
  }
  auto* held = new Held();
  held->width = pic.width;
  held->height = pic.height;
  const int cw = (pic.width + 1) / 2, ch = (pic.height + 1) / 2;
  if (pic.bit_depth == 10 && (pic.strides[0] & 1) == 0 && (pic.strides[1] & 1) == 0 &&
      pic.strides[1] == pic.strides[2]) {
    for (int i = 0; i < 3; i++) {
      held->planes[i] = pic.planes[i];
      held->row_len[i] = (int)(pic.strides[i] / 2);
    }
    fill_meta(env, meta_array, pic);
    jlong pts = pic.pts;
    env->SetLongArrayRegion(pts_out, 0, 1, &pts);
    held->pic = sd_detach_picture(d, &pic);
    if (!held->pic) {
      sd_release_picture(d, &pic);
      delete held;
      return SD_ERROR;
    }
  } else {
    const int ys = (pic.width + 31) & ~31, cs = (cw + 31) & ~31;
    held->owned = static_cast<uint16_t*>(malloc(((size_t)ys * pic.height + (size_t)cs * ch * 2) * 2));
    if (!held->owned) {
      sd_release_picture(d, &pic);
      delete held;
      return SD_ERROR;
    }
    uint16_t* y = held->owned;
    uint16_t* u = y + (size_t)ys * pic.height;
    uint16_t* v = u + (size_t)cs * ch;
    copy_plane(reinterpret_cast<uint8_t*>(y), ys * 2, pic.planes[0], pic.strides[0], pic.width, pic.height, pic.bit_depth);
    copy_plane(reinterpret_cast<uint8_t*>(u), cs * 2, pic.planes[1], pic.strides[1], cw, ch, pic.bit_depth);
    copy_plane(reinterpret_cast<uint8_t*>(v), cs * 2, pic.planes[2], pic.strides[2], cw, ch, pic.bit_depth);
    held->planes[0] = y; held->planes[1] = u; held->planes[2] = v;
    held->row_len[0] = ys; held->row_len[1] = cs; held->row_len[2] = cs;
    fill_meta(env, meta_array, pic);
    jlong pts = pic.pts;
    env->SetLongArrayRegion(pts_out, 0, 1, &pts);
    sd_release_picture(d, &pic);
  }
  jlong handle = reinterpret_cast<jlong>(held);
  env->SetLongArrayRegion(handle_out, 0, 1, &handle);
  return SD_OK;
}

// Uploads a held picture into three R16UI textures that are already
// allocated at (w, h), (cw, ch), (cw, ch). Must run on the GL thread.
JNIEXPORT void JNICALL Java_app_hdrtube_decoder_NativeDecoder_nUploadHeld(
    JNIEnv*, jclass, jlong handle, jint tex_y, jint tex_u, jint tex_v) {
  auto* held = reinterpret_cast<Held*>(handle);
  if (!held) return;
  const GLuint tex[3] = {(GLuint)tex_y, (GLuint)tex_u, (GLuint)tex_v};
  const int cw = (held->width + 1) / 2, ch = (held->height + 1) / 2;
  glPixelStorei(GL_UNPACK_ALIGNMENT, 2);
  for (int i = 0; i < 3; i++) {
    glActiveTexture(GL_TEXTURE0 + i);
    glBindTexture(GL_TEXTURE_2D, tex[i]);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, held->row_len[i]);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, i ? cw : held->width, i ? ch : held->height,
                    GL_RED_INTEGER, GL_UNSIGNED_SHORT, held->planes[i]);
  }
  glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
}

// Copies a held picture into packed planes (stride in bytes) in a direct
// buffer: Y, then U, then V. For tests and diagnostics.
JNIEXPORT jboolean JNICALL Java_app_hdrtube_decoder_NativeDecoder_nCopyHeld(
    JNIEnv* env, jclass, jlong handle, jobject buffer, jint y_stride, jint uv_stride) {
  auto* held = reinterpret_cast<Held*>(handle);
  auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
  if (!held || !dst) return JNI_FALSE;
  const int cw = (held->width + 1) / 2, ch = (held->height + 1) / 2;
  const size_t need = (size_t)y_stride * held->height + (size_t)uv_stride * ch * 2;
  if ((size_t)env->GetDirectBufferCapacity(buffer) < need) return JNI_FALSE;
  uint8_t* out[3] = {dst, dst + (size_t)y_stride * held->height,
                     dst + (size_t)y_stride * held->height + (size_t)uv_stride * ch};
  for (int i = 0; i < 3; i++) {
    const int w = i ? cw : held->width, hh = i ? ch : held->height, ds = i ? uv_stride : y_stride;
    const auto* src = static_cast<const uint16_t*>(held->planes[i]);
    for (int y = 0; y < hh; y++) memcpy(out[i] + (size_t)y * ds, src + (size_t)y * held->row_len[i], (size_t)w * 2);
  }
  return JNI_TRUE;
}

// --- Direct presentation to the display hardware (hwpresent.cc) ---

JNIEXPORT jint JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwProbe(JNIEnv*, jclass, jint w, jint h) {
  return hw_probe(w, h);
}

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwSurvey(JNIEnv* env, jclass) {
  return env->NewStringUTF(hw_survey().c_str());
}

JNIEXPORT jlong JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwCreate(JNIEnv* env, jclass, jobject surface) {
  ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
  if (!win) return 0;
  void* p = hw_create(win);
  ANativeWindow_release(win);  // the surface control keeps its own reference
  return reinterpret_cast<jlong>(p);
}

JNIEXPORT void JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwSetFrameRate(JNIEnv*, jclass, jlong p, jfloat fps) {
  hw_set_frame_rate(reinterpret_cast<void*>(p), fps);
}

JNIEXPORT jint JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwPresent(
    JNIEnv* env, jclass, jlong p, jlong handle, jint view_w, jint view_h, jint dataspace, jfloatArray md) {
  auto* held = reinterpret_cast<Held*>(handle);
  if (!p || !held) return HW_ERROR;
  HwFrame f;
  for (int i = 0; i < 3; i++) {
    f.planes[i] = held->planes[i];
    f.row_len[i] = held->row_len[i];
  }
  f.width = held->width;
  f.height = held->height;
  float m[12];
  const float* mp = nullptr;
  if (md && env->GetArrayLength(md) >= 12) {
    env->GetFloatArrayRegion(md, 0, 12, m);
    mp = m;
  }
  return hw_present(reinterpret_cast<void*>(p), f, view_w, view_h, dataspace, mp);
}

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwStats(JNIEnv* env, jclass, jlong p) {
  return env->NewStringUTF(hw_stats(reinterpret_cast<void*>(p)).c_str());
}

JNIEXPORT void JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwHide(JNIEnv*, jclass, jlong p) {
  hw_hide(reinterpret_cast<void*>(p));
}

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwInfo(JNIEnv* env, jclass, jlong p) {
  return env->NewStringUTF(hw_info(reinterpret_cast<void*>(p)));
}

JNIEXPORT void JNICALL Java_app_hdrtube_decoder_NativeDecoder_nHwDestroy(JNIEnv*, jclass, jlong p) {
  hw_destroy(reinterpret_cast<void*>(p));
}

// Frees a held picture. Safe from any thread and after nClose.
JNIEXPORT void JNICALL Java_app_hdrtube_decoder_NativeDecoder_nReleaseHeld(JNIEnv*, jclass, jlong handle) {
  free_held(reinterpret_cast<Held*>(handle));
}

JNIEXPORT void JNICALL Java_app_hdrtube_decoder_NativeDecoder_nFlush(JNIEnv*, jclass, jlong h) {
  sd_flush(ctx(h));
}

JNIEXPORT void JNICALL Java_app_hdrtube_decoder_NativeDecoder_nClose(JNIEnv*, jclass, jlong h) {
  sd_close(ctx(h));
}

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nLastError(JNIEnv* env, jclass,
                                                                           jlong h) {
  return env->NewStringUTF(sd_last_error(ctx(h)));
}

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nBackendVersion(JNIEnv* env, jclass,
                                                                                jlong h) {
  return env->NewStringUTF(sd_backend_version(ctx(h)));
}

JNIEXPORT jboolean JNICALL Java_app_hdrtube_decoder_NativeDecoder_nIsRemote(JNIEnv*, jclass, jlong h) {
  return sd_is_remote(ctx(h)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nVersion(JNIEnv* env, jclass,
                                                                         jint codec) {
  return env->NewStringUTF(sd_version(codec));
}

}  // extern "C"
