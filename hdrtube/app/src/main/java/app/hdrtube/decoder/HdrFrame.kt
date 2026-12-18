package app.hdrtube.decoder

import androidx.media3.decoder.DecoderOutputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer

/** Transfer functions the renderer knows how to output. */
enum class Transfer { SDR, PQ, HLG }

/** Static HDR metadata (SMPTE ST 2086 + CTA-861.3), in the units EGL expects. */
data class HdrStaticInfo(
  val redX: Float, val redY: Float,
  val greenX: Float, val greenY: Float,
  val blueX: Float, val blueY: Float,
  val whiteX: Float, val whiteY: Float,
  val maxLuminance: Float, val minLuminance: Float,
  val maxCll: Float, val maxFall: Float,
) {
  companion object {
    /** Typical mastering display for YouTube HDR uploads: P3-D65, 1000 nits. */
    val DEFAULT = HdrStaticInfo(
      0.680f, 0.320f, 0.265f, 0.690f, 0.150f, 0.060f, 0.3127f, 0.3290f,
      1000f, 0.0001f, 1000f, 400f,
    )
  }
}

/**
 * Output buffer carrying one decoded frame as 16-bit 4:2:0 planes (10-bit
 * values), plus the colour description needed to display it.
 */
class HdrFrame(owner: DecoderOutputBuffer.Owner<VideoDecoderOutputBuffer>) :
  VideoDecoderOutputBuffer(owner) {
  var transfer: Transfer = Transfer.PQ
  var bt2020: Boolean = true
  var fullRange: Boolean = false
  var hdrInfo: HdrStaticInfo? = null
  var bitDepth: Int = 10
}
