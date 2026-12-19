package app.hdrtube.decoder

import android.os.Handler
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Video renderer that decodes VP9 (incl. Profile 2) and AV1 (incl. 10-bit) in
 * software and hands 10-bit frames to an [app.hdrtube.render.HdrVideoView].
 */
class HdrVideoRenderer(
  private val config: DecoderConfig,
  eventHandler: Handler?,
  eventListener: VideoRendererEventListener?,
) : DecoderVideoRenderer(
  /* allowedJoiningTimeMs= */ 5000,
  eventHandler,
  eventListener,
  /* maxDroppedFramesToNotify= */ 50,
) {
  private var decoder: SoftHdrDecoder? = null

  /** Frames decoded by the current decoder (for the stats overlay). */
  val decodedFrames: Long get() = decoder?.decodedFrames ?: 0
  val decoderName: String? get() = decoder?.name
  val helperError: String? get() = decoder?.helperError
  fun takeWaitStats(): String? = decoder?.takeWaitStats()

  override fun getName() = "HdrVideoRenderer"

  /** Decoded frames waiting for display (how far the decoder is ahead). */
  val queuedAhead: Int get() = decoder?.queuedOutputCount ?: 0

  /** How early (positive) or late (negative) the next frame is, in µs. */
  @Volatile var lastEarlyUs = 0L
    private set

  // Media3 drops any frame more than 30 ms late. Dropping a frame we already
  // decoded saves no decoding, so a decoder running just under real time
  // would show almost nothing. Showing slightly late frames (the player's
  // pacing then slows the clock a little, see PlayerActivity) keeps motion
  // smooth; frames are only dropped once well behind.
  override fun shouldDropOutputBuffer(earlyUs: Long, elapsedRealtimeUs: Long): Boolean {
    lastEarlyUs = earlyUs
    return earlyUs < -LATE_DROP_US
  }

  // Start-up cushion. Playback normally starts as soon as one frame is ready,
  // so a software decoder starts behind the clock and drops frames until it
  // catches up, which at 1080p60 on a Shield TV it may never do. Holding
  // "ready" until a few frames are decoded ahead fixes that.
  private var cushionReady = false
  private var cushionStartMs = 0L

  override fun isReady(): Boolean {
    if (!super.isReady()) return false
    if (cushionReady) return true
    val d = decoder ?: return true
    val now = android.os.SystemClock.elapsedRealtime()
    if (cushionStartMs == 0L) cushionStartMs = now
    if (d.queuedOutputCount >= CUSHION_FRAMES || now - cushionStartMs > CUSHION_MAX_WAIT_MS) {
      cushionReady = true
    }
    return cushionReady
  }

  override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
    super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
    cushionReady = false
    cushionStartMs = 0L
  }

  override fun supportsFormat(format: Format): Int {
    val mime = format.sampleMimeType
    if (!NativeDecoder.isAvailable ||
      (mime != MimeTypes.VIDEO_VP9 && mime != MimeTypes.VIDEO_AV1)
    ) {
      return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
    }
    if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
      return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
    }
    return RendererCapabilities.create(
      C.FORMAT_HANDLED,
      RendererCapabilities.ADAPTIVE_SEAMLESS,
      RendererCapabilities.TUNNELING_NOT_SUPPORTED,
    )
  }

  override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): SoftHdrDecoder {
    val codec = if (format.sampleMimeType == MimeTypes.VIDEO_AV1) NativeDecoder.CODEC_AV1
    else NativeDecoder.CODEC_VP9
    val inputSize = if (format.maxInputSize != Format.NO_VALUE) format.maxInputSize else 2 * 1024 * 1024
    cushionReady = false
    cushionStartMs = 0L
    return SoftHdrDecoder(codec, config, inputSize, colorHintsFor(format)).also {
      it.outputMode = outputModeForDecoder
      decoder = it
    }
  }

  private var outputModeForDecoder = C.VIDEO_OUTPUT_MODE_NONE

  override fun setDecoderOutputMode(outputMode: Int) {
    outputModeForDecoder = outputMode
    decoder?.outputMode = outputMode
  }

  override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
    // Only the HdrVideoView (YUV output mode) is supported.
    outputBuffer.release()
  }

  override fun canReuseDecoder(
    decoderName: String,
    oldFormat: Format,
    newFormat: Format,
  ): DecoderReuseEvaluation {
    if (oldFormat.sampleMimeType != newFormat.sampleMimeType) {
      return super.canReuseDecoder(decoderName, oldFormat, newFormat)
    }
    decoder?.colorHints = colorHintsFor(newFormat)
    return DecoderReuseEvaluation(
      decoderName, oldFormat, newFormat,
      DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION, 0,
    )
  }

  override fun onDisabled() {
    decoder = null
    super.onDisabled()
  }

  companion object {
    fun colorHintsFor(format: Format): ColorHints {
      val fromCodecs = CodecString.parse(format.codecs)
      val ci = format.colorInfo
      val transfer = when (ci?.colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> Transfer.PQ
        C.COLOR_TRANSFER_HLG -> Transfer.HLG
        C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_GAMMA_2_2 -> Transfer.SDR
        else -> fromCodecs?.transfer ?: Transfer.SDR
      }
      val bt2020 = ci?.colorSpace == C.COLOR_SPACE_BT2020 || (fromCodecs?.bt2020 ?: false) ||
        transfer != Transfer.SDR
      val fullRange = ci?.colorRange == C.COLOR_RANGE_FULL
      val hdrInfo = ci?.hdrStaticInfo?.let { parseHdrStaticInfo(it) }
        ?: if (transfer != Transfer.SDR) HdrStaticInfo.DEFAULT else null
      return ColorHints(transfer, bt2020, fullRange, hdrInfo)
    }

    /** Parses Media3's CTA-861.3 "Type 1" static info block. */
    fun parseHdrStaticInfo(data: ByteArray): HdrStaticInfo? {
      if (data.size < 25 || data[0].toInt() != 0) return null
      val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
      b.position(1)
      val v = IntArray(12) { b.short.toInt() and 0xFFFF }
      if (v[8] == 0) return null
      val c = { i: Int -> v[i] / 50000f }
      return HdrStaticInfo(
        c(0), c(1), c(2), c(3), c(4), c(5), c(6), c(7),
        maxLuminance = v[8].toFloat(),
        minLuminance = maxOf(v[9].toFloat(), 0.0001f),
        maxCll = v[10].toFloat(),
        maxFall = v[11].toFloat(),
      )
    }
  }
}

/** Colour fields from RFC 6381-style codec strings ("vp09.02.51.10.01.09.16.09.00", "av01.0.08M.10.0.110.09.16.09.0"). */
data class CodecString(val bitDepth: Int, val transfer: Transfer?, val bt2020: Boolean) {
  companion object {
    fun parse(codecs: String?): CodecString? {
      val c = codecs?.split(',')?.map { it.trim() }
        ?.firstOrNull { it.startsWith("vp09") || it.startsWith("av01") } ?: return null
      val p = c.split('.')
      return try {
        when {
          p[0] == "vp09" && p.size >= 4 -> {
            val trc = p.getOrNull(6)?.toInt()
            CodecString(p[3].toInt(), trcOf(trc), p.getOrNull(5)?.toInt() == 9)
          }
          p[0] == "av01" && p.size >= 4 -> {
            val trc = p.getOrNull(7)?.toInt()
            CodecString(p[3].toInt(), trcOf(trc), p.getOrNull(6)?.toInt() == 9)
          }
          else -> null
        }
      } catch (e: NumberFormatException) {
        null
      }
    }

    private fun trcOf(v: Int?) = when (v) {
      16 -> Transfer.PQ
      18 -> Transfer.HLG
      null -> null
      else -> Transfer.SDR
    }
  }
}

private const val LATE_DROP_US = 60_000L
private const val CUSHION_FRAMES = 10
private const val CUSHION_MAX_WAIT_MS = 3000L
