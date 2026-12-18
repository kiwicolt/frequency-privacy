// JNI bridge between app.hdrtube.decoder.NativeDecoder and softdec.
//
// Decoded pictures are copied into the VideoDecoderOutputBuffer's direct
// ByteBuffer as three planes of 16-bit little-endian samples holding 10-bit
// values (8-bit streams are widened, 12-bit narrowed), so the GL renderer only
// ever deals with one layout.
#include <android/log.h>
#include <jni.h>
#include <string.h>

#include <mutex>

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
    JNIEnv*, jclass, jint codec, jint threads, jint max_frame_delay, jboolean film_grain) {
  SdOptions o = {threads, max_frame_delay, film_grain ? 1 : 0};
  char err[256] = {0};
  SdDecoder* d = sd_open(codec, &o, err, sizeof(err));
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

  jint m[META_COUNT] = {0};
  m[META_WIDTH] = w;
  m[META_HEIGHT] = h2;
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
  jlong pts = pic.pts;
  env->SetLongArrayRegion(pts_out, 0, 1, &pts);
  sd_release_picture(d, &pic);
  return SD_OK;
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

JNIEXPORT jstring JNICALL Java_app_hdrtube_decoder_NativeDecoder_nVersion(JNIEnv* env, jclass,
                                                                         jint codec) {
  return env->NewStringUTF(sd_version(codec));
}

}  // extern "C"
