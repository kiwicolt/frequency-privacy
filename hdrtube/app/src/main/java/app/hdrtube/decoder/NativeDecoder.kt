package app.hdrtube.decoder

import androidx.media3.decoder.VideoDecoderOutputBuffer
import java.nio.ByteBuffer

/** JNI entry points of libsoftdec.so (see app/src/main/cpp/softdec_jni.cc). */
object NativeDecoder {
  const val OK = 0
  const val AGAIN = 1
  const val EOF = 2
  const val ERROR = -1
  const val UNSUPPORTED_LAYOUT = -2

  const val CODEC_AV1 = 1
  const val CODEC_VP9 = 2

  // Indices into the meta array filled by nReceive.
  const val META_WIDTH = 0
  const val META_HEIGHT = 1
  const val META_BIT_DEPTH = 2
  const val META_PRIMARIES = 3
  const val META_TRANSFER = 4
  const val META_MATRIX = 5
  const val META_FULL_RANGE = 6
  const val META_HAS_MDCV = 7
  const val META_MDCV_RX = 8 // then RY GX GY BX BY WX WY
  const val META_MDCV_MAX_LUM = 16
  const val META_MDCV_MIN_LUM = 17
  const val META_HAS_CLL = 18
  const val META_MAX_CLL = 19
  const val META_MAX_FALL = 20
  const val META_COUNT = 21

  val isAvailable: Boolean by lazy {
    try {
      System.loadLibrary("softdec")
      true
    } catch (t: Throwable) {
      // Already loaded some other way (e.g. System.load in host tests)?
      try {
        nVersion(CODEC_AV1)
        true
      } catch (u: Throwable) {
        false
      }
    }
  }

  @JvmStatic external fun nOpen(
    codec: Int, threads: Int, maxFrameDelay: Int, filmGrain: Boolean, skipFilters: Int,
    helperPath: String?,
  ): Long
  /** Decoder version in use, e.g. "1.5.5 (64-bit process)" for the helper. */
  @JvmStatic external fun nBackendVersion(ctx: Long): String
  /** True if decoding runs in the helper process. */
  @JvmStatic external fun nIsRemote(ctx: Long): Boolean
  @JvmStatic external fun nOpenError(): String
  @JvmStatic external fun nSend(ctx: Long, data: ByteBuffer, offset: Int, size: Int, pts: Long): Int
  @JvmStatic external fun nDrain(ctx: Long): Int
  @JvmStatic external fun nReceive(ctx: Long, out: VideoDecoderOutputBuffer, meta: IntArray, pts: LongArray): Int
  /** Zero-copy receive: on OK, handle[0] is a picture handle (see nUploadHeld / nReleaseHeld). */
  @JvmStatic external fun nReceiveHeld(ctx: Long, meta: IntArray, pts: LongArray, handle: LongArray): Int
  /** Uploads a held picture into three pre-allocated R16UI textures. GL thread only. */
  @JvmStatic external fun nUploadHeld(handle: Long, texY: Int, texU: Int, texV: Int)
  /** Copies a held picture into packed 16-bit planes (Y, U, V) in a direct buffer. */
  @JvmStatic external fun nCopyHeld(handle: Long, out: ByteBuffer, yStride: Int, uvStride: Int): Boolean
  /** Frees a held picture; any thread, also after nClose. */
  @JvmStatic external fun nReleaseHeld(handle: Long)

  // Direct presentation to the display hardware (10-bit RGB layer, see hwpresent.cc).
  const val HW_OK = 0
  const val HW_DROPPED = 1
  /** Bit 0: Android 10+ APIs present; bit 1: 10-bit RGB render targets the display can show. */
  @JvmStatic external fun nHwProbe(width: Int, height: Int): Int
  @JvmStatic external fun nHwCreate(surface: android.view.Surface): Long
  @JvmStatic external fun nHwSetFrameRate(presenter: Long, fps: Float)
  /**
   * GL thread, context current: binds a free 10-bit render target of width x height.
   * HW_OK, HW_DROPPED (none free soon) or < 0. Draw the frame, then call [nHwEnd].
   */
  @JvmStatic external fun nHwBegin(presenter: Long, width: Int, height: Int): Int
  /** Shows the frame drawn since [nHwBegin], letterboxed into the view. */
  @JvmStatic external fun nHwEnd(presenter: Long, viewW: Int, viewH: Int, metadata: FloatArray?): Int
  @JvmStatic external fun nHwStats(presenter: Long): String
  @JvmStatic external fun nHwHide(presenter: Long)
  @JvmStatic external fun nHwDestroy(presenter: Long)
  @JvmStatic external fun nFlush(ctx: Long)
  @JvmStatic external fun nClose(ctx: Long)
  @JvmStatic external fun nLastError(ctx: Long): String
  @JvmStatic external fun nVersion(codec: Int): String
}
