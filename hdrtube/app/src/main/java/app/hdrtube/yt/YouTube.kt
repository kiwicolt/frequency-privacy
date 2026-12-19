package app.hdrtube.yt

import com.grack.nanojson.JsonObject
import app.hdrtube.account.Channel
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.YoutubeStreamHelper
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.utils.Parser
import java.util.Locale

/** One entry in a browse/search list. */
data class VideoItem(
  val id: String,
  val title: String,
  val channel: String,
  val durationSec: Long,
  val thumbnailUrl: String?,
  val views: Long,
  val isLive: Boolean,
  /** The uploader's channel page, for subscribing (any youtube.com channel URL form). */
  val channelUrl: String? = null,
)

data class ListPage(val items: List<VideoItem>, val next: Page?)

enum class VideoCodec { VP9, AV1, AVC }

/** One adaptive format from the player response. */
data class AdaptiveFormat(
  val itag: Int,
  val url: String,
  val mimeType: String, // e.g. video/webm
  val codecs: String,   // e.g. vp09.02.51.10.01.09.16.09.00
  val bitrate: Int,
  val width: Int,
  val height: Int,
  val fps: Int,
  val initStart: Long, val initEnd: Long,
  val indexStart: Long, val indexEnd: Long,
  val contentLength: Long,
  val approxDurationMs: Long,
  val isHdr: Boolean,
  val audioSampleRate: Int,
  val audioChannels: Int,
  val audioIsDefault: Boolean,
  val audioTrackName: String?,
  val isDrc: Boolean,
  /** H.273 transfer characteristics from colorInfo (16 = PQ, 18 = HLG), or -1. */
  val transfer: Int,
) {
  val isVideo get() = mimeType.startsWith("video/")
  val isAudio get() = mimeType.startsWith("audio/")
  val codec: VideoCodec?
    get() = when {
      codecs.startsWith("vp09") || codecs.startsWith("vp9") -> VideoCodec.VP9
      codecs.startsWith("av01") -> VideoCodec.AV1
      codecs.startsWith("avc1") -> VideoCodec.AVC
      else -> null
    }
  val hasSegmentIndex get() = indexEnd > 0 && initEnd >= 0
}

data class VideoDetails(
  val id: String,
  val title: String,
  val channel: String,
  val durationSec: Long,
  val isLive: Boolean,
  val hlsManifestUrl: String?,
  val formats: List<AdaptiveFormat>,
) {
  val hdrVideo get() = formats.filter { it.isVideo && it.isHdr && it.hasSegmentIndex }
  val sdrVideo get() = formats.filter { it.isVideo && !it.isHdr && it.hasSegmentIndex }
  val audio get() = formats.filter { it.isAudio && it.hasSegmentIndex }
}

class PlaybackException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Thin layer over NewPipeExtractor. All calls block; run them off the main thread. */
object YouTube {
  // HDR itags: VP9.2 330-337, AV1 HDR 694-702. Also detected via codec string / colorInfo.
  private val HDR_ITAGS = (330..337).toSet() + (694..702).toSet()

  private val service get() = ServiceList.YouTube
  private val localization get() = NewPipe.getPreferredLocalization() ?: Localization.DEFAULT
  private val country get() = NewPipe.getPreferredContentCountry() ?: ContentCountry.DEFAULT

  fun search(query: String, hdrOnly: Boolean, page: Page? = null): ListPage {
    // ", hdr" is YouTube's own shorthand for the HDR search filter.
    val q = if (hdrOnly) "$query, hdr" else query
    val handler = service.searchQHFactory.fromQuery(q, listOf("videos"), "")
    return if (page == null) {
      val info = SearchInfo.getInfo(service, handler)
      ListPage(info.relatedItems.mapNotNull { (it as? StreamInfoItem)?.toItem() }, info.nextPage)
    } else {
      val more = SearchInfo.getMoreItems(service, handler, page)
      ListPage(more.items.mapNotNull { (it as? StreamInfoItem)?.toItem() }, more.nextPage)
    }
  }

  data class Kiosk(val id: String, val title: String)

  fun kiosks(): List<Kiosk> = service.kioskList.availableKiosks.map { Kiosk(it, prettyKiosk(it)) }

  fun kiosk(id: String, page: Page? = null): ListPage {
    val url = service.kioskList.getListLinkHandlerFactoryByType(id).fromId(id).url
    return if (page == null) {
      val info = KioskInfo.getInfo(service, url)
      ListPage(info.relatedItems.mapNotNull { (it as? StreamInfoItem)?.toItem() }, info.nextPage)
    } else {
      val more = KioskInfo.getMoreItems(service, url, page)
      ListPage(more.items.mapNotNull { (it as? StreamInfoItem)?.toItem() }, more.nextPage)
    }
  }

  private fun prettyKiosk(id: String) =
    id.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace('_', ' ')
      .replaceFirstChar { it.titlecase(Locale.getDefault()) }

  /** Extracts a video id from a YouTube URL or returns the input if it already looks like one. */
  fun parseVideoId(input: String): String? {
    val s = input.trim()
    if (Regex("^[A-Za-z0-9_-]{11}$").matches(s)) return s
    return try {
      service.streamLHFactory.fromUrl(s).id
    } catch (e: Exception) {
      null
    }
  }

  private fun StreamInfoItem.toItem(): VideoItem? {
    val id = try {
      service.streamLHFactory.fromUrl(url).id
    } catch (e: Exception) {
      return null
    }
    return VideoItem(
      id = id,
      title = name ?: "",
      channel = uploaderName ?: "",
      durationSec = duration,
      thumbnailUrl = thumbnails.maxByOrNull { it.height }?.url,
      views = viewCount,
      isLive = streamType.name.contains("LIVE"),
      channelUrl = uploaderUrl,
    )
  }

  /** A channel's id and name from any channel link (UC id, @handle, /c/, /user/). */
  fun resolveChannel(url: String): Channel {
    val info = ChannelInfo.getInfo(service, url)
    val id = CHANNEL_ID.find(info.id ?: "")?.value ?: CHANNEL_ID.find(info.url ?: "")?.value
      ?: throw PlaybackException("No channel at $url")
    return Channel(id, info.name ?: "")
  }

  fun channelIdIn(url: String?): String? = url?.let { CHANNEL_ID.find(it)?.value }

  private val CHANNEL_ID = Regex("UC[A-Za-z0-9_-]{22}")

  /** A channel's uploads, newest first, paged. Shorts and live tabs are not included. */
  fun channelVideos(url: String): suspend (Page?) -> ListPage {
    var tab: ListLinkHandler? = null
    return { page ->
      val t = tab ?: ChannelInfo.getInfo(service, url).tabs
        .let { tabs -> tabs.firstOrNull { ChannelTabs.VIDEOS in it.contentFilters } ?: tabs.first() }
        .also { tab = it }
      if (page == null) {
        val info = ChannelTabInfo.getInfo(service, t)
        ListPage(info.relatedItems.mapNotNull { (it as? StreamInfoItem)?.toItem() }, info.nextPage)
      } else {
        val more = ChannelTabInfo.getMoreItems(service, t, page)
        ListPage(more.items.mapNotNull { (it as? StreamInfoItem)?.toItem() }, more.nextPage)
      }
    }
  }

  /**
   * A channel's newest uploads (Videos tab, so no Shorts) with their upload
   * times, which YouTube gives only roughly ("2 days ago"). Used when the
   * channel's feed doesn't answer.
   */
  fun channelLatest(channelId: String): List<Pair<VideoItem, Long>> {
    val info = ChannelInfo.getInfo(service, "https://www.youtube.com/channel/$channelId")
    val tab = info.tabs.firstOrNull { ChannelTabs.VIDEOS in it.contentFilters } ?: return emptyList()
    return ChannelTabInfo.getInfo(service, tab).relatedItems.mapNotNull { it as? StreamInfoItem }
      .mapNotNull { s -> s.toItem()?.let { it to (s.uploadDate?.instant?.epochSecond ?: 0L) } }
  }

  /** A public (or unlisted) playlist's title. */
  fun playlistTitle(playlistId: String): String =
    PlaylistInfo.getInfo(service, playlistUrl(playlistId)).name ?: playlistId

  fun playlist(playlistId: String, page: Page?): ListPage {
    val url = playlistUrl(playlistId)
    return if (page == null) {
      val info = PlaylistInfo.getInfo(service, url)
      ListPage(info.relatedItems.mapNotNull { it.toItem() }, info.nextPage)
    } else {
      val more = PlaylistInfo.getMoreItems(service, url, page)
      ListPage(more.items.mapNotNull { it.toItem() }, more.nextPage)
    }
  }

  private fun playlistUrl(id: String) = "https://www.youtube.com/playlist?list=$id"

  /**
   * Fetches the format list with the visionOS InnerTube client (the client
   * NewPipeExtractor uses for playback), keeping the HDR formats that
   * NewPipeExtractor's own itag table filters out.
   */
  fun details(videoId: String): VideoDetails {
    val cpn = YoutubeParsingHelper.generateContentPlaybackNonce()
    val response = YoutubeStreamHelper.getVisionOsPlayerResponse(country, localization, videoId, cpn)
    val playability = response.getObject("playabilityStatus")
    val status = playability.getString("status", "OK")
    if (!status.equals("OK", ignoreCase = true)) {
      throw PlaybackException(playability.getString("reason") ?: "Video unavailable ($status)")
    }
    val vd = response.getObject("videoDetails")
    val streaming = response.getObject("streamingData")
    val durationSec = vd.getString("lengthSeconds", "0").toLongOrNull() ?: 0
    val formats = streaming.getArray("adaptiveFormats").streamAsJsonObjects()
      .map { parseFormat(videoId, it, cpn, durationSec) }
      .collect(java.util.stream.Collectors.toList())
      .filterNotNull()
    return VideoDetails(
      id = videoId,
      title = vd.getString("title", ""),
      channel = vd.getString("author", ""),
      durationSec = durationSec,
      isLive = vd.getBoolean("isLive", false),
      hlsManifestUrl = streaming.getString("hlsManifestUrl"),
      formats = formats,
    )
  }

  private fun parseFormat(videoId: String, f: JsonObject, cpn: String, durationSec: Long): AdaptiveFormat? {
    return try {
      var url = f.getString("url")
      if (url == null) {
        val cipher = f.getString("signatureCipher") ?: f.getString("cipher") ?: return null
        val map = Parser.compatParseMap(cipher)
        val sig = YoutubeJavaScriptPlayerManager.deobfuscateSignature(videoId, map["s"] ?: "")
        url = map["url"] + "&" + map["sp"] + "=" + sig
      }
      url = YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, url!!)
      url += "&cpn=$cpn"

      val mime = f.getString("mimeType", "")
      val type = mime.substringBefore(';').trim()
      var codecs = Regex("codecs=\"([^\"]+)\"").find(mime)?.groupValues?.get(1) ?: ""
      val itag = f.getInt("itag")
      val color = f.getObject("colorInfo")
      val trcName = color.getString("transferCharacteristics", "")
      val trc = when {
        trcName.contains("SMPTEST2084") -> 16
        trcName.contains("ARIB_STD_B67") -> 18
        trcName.contains("BT709") -> 1
        else -> -1
      }
      val isHdr = itag in HDR_ITAGS || trc == 16 || trc == 18 ||
        codecs.startsWith("vp9.2") || codecs.matches(Regex("^vp09\\.0[23]\\..*")) ||
        codecs.matches(Regex("^av01\\.\\d\\.\\d+[MH]\\.(10|12)\\..*"))
      // YouTube labels VP9 HDR just "vp9.2"; spell out the full codec string
      // (profile 2, 10-bit, BT.2020, PQ/HLG) so the player knows the transfer.
      if (codecs == "vp9.2") {
        codecs = "vp09.02.51.10.01.09.${if (trc == 18) 18 else 16}.09.00"
      }
      val init = f.getObject("initRange")
      val index = f.getObject("indexRange")
      val audioTrack = f.getObject("audioTrack")
      AdaptiveFormat(
        itag = itag,
        url = url,
        mimeType = type,
        codecs = codecs,
        bitrate = f.getInt("bitrate"),
        width = f.getInt("width"),
        height = f.getInt("height"),
        fps = f.getInt("fps"),
        initStart = init.getString("start", "-1").toLong(),
        initEnd = init.getString("end", "-1").toLong(),
        indexStart = index.getString("start", "-1").toLong(),
        indexEnd = index.getString("end", "-1").toLong(),
        contentLength = f.getString("contentLength", "-1").toLong(),
        approxDurationMs = f.getString("approxDurationMs", "${durationSec * 1000}").toLong(),
        isHdr = isHdr,
        audioSampleRate = f.getString("audioSampleRate", "0").toIntOrNull() ?: 0,
        audioChannels = f.getInt("audioChannels", 2),
        audioIsDefault = audioTrack.getBoolean("audioIsDefault", true),
        audioTrackName = audioTrack.getString("displayName"),
        isDrc = f.getBoolean("isDrc", false),
        transfer = trc,
      )
    } catch (e: Exception) {
      null
    }
  }
}
