package app.hdrtube.yt

import java.util.Locale

/**
 * Builds a static on-demand DASH manifest from YouTube adaptive formats, so
 * ExoPlayer can fetch each fragment with small byte-range requests via the
 * sidx (segment index) each format carries.
 */
object DashManifest {
  fun build(video: List<AdaptiveFormat>, audio: List<AdaptiveFormat>, durationSec: Long): String {
    val durMs = (video + audio).maxOfOrNull { it.approxDurationMs }?.takeIf { it > 0 } ?: durationSec * 1000
    val sb = StringBuilder()
    sb.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
    sb.append("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011" type="static" minBufferTime="PT1.5S" """)
    sb.append("""mediaPresentationDuration="PT${String.format(Locale.US, "%.3f", durMs / 1000.0)}S">""").append('\n')
    sb.append("<Period>\n")
    video.groupBy { it.mimeType }.forEach { (mime, list) -> adaptationSet(sb, mime, "video", list) }
    audio.groupBy { it.mimeType }.forEach { (mime, list) -> adaptationSet(sb, mime, "audio", list) }
    sb.append("</Period>\n</MPD>\n")
    return sb.toString()
  }

  private fun adaptationSet(sb: StringBuilder, mime: String, type: String, list: List<AdaptiveFormat>) {
    sb.append("""<AdaptationSet mimeType="$mime" contentType="$type" subsegmentAlignment="true" subsegmentStartsWithSAP="1">""").append('\n')
    for (f in list) {
      sb.append("""<Representation id="${f.itag}" codecs="${xml(f.codecs)}" bandwidth="${f.bitrate}"""")
      if (type == "video") {
        sb.append(""" width="${f.width}" height="${f.height}" frameRate="${f.fps}"""")
      } else {
        sb.append(""" audioSamplingRate="${f.audioSampleRate}"""")
      }
      sb.append(">\n")
      if (type == "audio") {
        sb.append("""<AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="${f.audioChannels}"/>""").append('\n')
      }
      sb.append("<BaseURL>").append(xml(f.url)).append("</BaseURL>\n")
      sb.append("""<SegmentBase indexRange="${f.indexStart}-${f.indexEnd}"><Initialization range="${f.initStart}-${f.initEnd}"/></SegmentBase>""").append('\n')
      sb.append("</Representation>\n")
    }
    sb.append("</AdaptationSet>\n")
  }

  private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
