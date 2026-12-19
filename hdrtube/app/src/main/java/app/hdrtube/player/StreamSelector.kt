package app.hdrtube.player

import app.hdrtube.util.CodecPreference
import app.hdrtube.yt.AdaptiveFormat
import app.hdrtube.yt.VideoCodec
import app.hdrtube.yt.VideoDetails

/** What we decided to play. */
data class Selection(
  val hdr: Boolean,
  val video: List<AdaptiveFormat>, // one codec + container, ascending height
  val audio: AdaptiveFormat?,
  val reason: String,
)

object StreamSelector {
  fun select(d: VideoDetails, maxHeight: Int, codecPref: CodecPreference): Selection? {
    val audio = pickAudio(d.audio)
    val hdr = d.hdrVideo.filter { it.codec == VideoCodec.VP9 || it.codec == VideoCodec.AV1 }
    if (hdr.isNotEmpty()) {
      val order = when (if (codecPref == CodecPreference.AUTO) app.hdrtube.util.CpuInfo.autoCodec() else codecPref) {
        CodecPreference.VP9_FIRST -> listOf(VideoCodec.VP9, VideoCodec.AV1)
        CodecPreference.AV1_FIRST -> listOf(VideoCodec.AV1, VideoCodec.VP9)
        CodecPreference.VP9_ONLY -> listOf(VideoCodec.VP9)
        CodecPreference.AV1_ONLY -> listOf(VideoCodec.AV1)
        CodecPreference.AUTO -> listOf(VideoCodec.AV1, VideoCodec.VP9)
      }
      for (codec in order) {
        val reps = ladder(hdr.filter { it.codec == codec }, maxHeight)
        if (reps.isNotEmpty()) {
          return Selection(true, reps, audio, "HDR ${codec.name} up to ${reps.last().height}p")
        }
      }
    }
    // SDR: let the Shield's hardware decoders handle H.264 / VP9 profile 0.
    val sdr = d.sdrVideo.filter {
      it.codec == VideoCodec.AVC || (it.codec == VideoCodec.VP9 && it.codecs == "vp9")
    }
    val vp9 = ladder(sdr.filter { it.codec == VideoCodec.VP9 }, maxOf(maxHeight, 2160))
    val avc = ladder(sdr.filter { it.codec == VideoCodec.AVC }, maxOf(maxHeight, 2160))
    val reps = if (vp9.isNotEmpty()) vp9 else avc
    if (reps.isEmpty()) return null
    val why = if (d.hdrVideo.isEmpty()) "no HDR version of this video" else "HDR codec filtered by settings"
    return Selection(false, reps, audio, "SDR ${reps.last().codec} (${why})")
  }

  /** Formats of one container up to maxHeight (or the smallest one if none fit), ascending. */
  private fun ladder(formats: List<AdaptiveFormat>, maxHeight: Int): List<AdaptiveFormat> {
    if (formats.isEmpty()) return emptyList()
    val mime = formats.groupBy { it.mimeType }.maxByOrNull { it.value.size }!!.key
    val sameMime = formats.filter { it.mimeType == mime }
      .groupBy { it.height }.map { (_, v) -> v.maxBy { it.fps * 100_000_000L + it.bitrate } }
      .sortedBy { it.height }
    val fit = sameMime.filter { minOf(it.height, it.width) <= maxHeight }
    return fit.ifEmpty { listOf(sameMime.first()) }
  }

  private fun pickAudio(audio: List<AdaptiveFormat>): AdaptiveFormat? {
    val nonDrc = audio.filter { !it.isDrc }.ifEmpty { audio }
    val defaults = nonDrc.filter { it.audioIsDefault }.ifEmpty { nonDrc }
    return defaults.filter { it.mimeType == "audio/webm" }.maxByOrNull { it.bitrate }
      ?: defaults.maxByOrNull { it.bitrate }
  }
}
