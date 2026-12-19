package app.hdrtube.library

import app.hdrtube.account.Channel
import app.hdrtube.net.Http
import app.hdrtube.yt.ListPage
import app.hdrtube.yt.VideoItem
import app.hdrtube.yt.YouTube
import com.grack.nanojson.JsonParser
import okhttp3.Request
import org.schabi.newpipe.extractor.Page
import java.time.OffsetDateTime
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Newest uploads across a set of channels, newest first, from each channel's
 * public feed (youtube.com/feeds/videos.xml). Needs no sign-in and no API key.
 * Shorts are left out.
 *
 * [details], when given (signed in), replaces the feed's entries with the
 * YouTube Data API's, which adds durations and drops premieres that haven't started.
 */
class SubscriptionFeed(
  private val channels: () -> List<Channel>,
  private val details: ((List<String>) -> Map<String, VideoItem>)? = null,
) {
  @Volatile private var feed: List<VideoItem>? = null

  /** Channels whose feed didn't load on the last refresh. */
  @Volatile var failedChannels = 0
    private set

  /** The first page (page == null) rebuilds the feed; later pages slice it. */
  fun page(page: Page?): ListPage {
    val all = if (page == null || feed == null) build().also { feed = it } else feed!!
    val offset = page?.id?.toIntOrNull() ?: 0
    val end = minOf(offset + PAGE, all.size)
    val next = if (end < all.size) Page(PAGE_URL, end.toString()) else null
    return ListPage(all.subList(offset, end), next)
  }

  private fun build(): List<VideoItem> {
    val list = channels().distinctBy { it.id }
    if (list.isEmpty()) return emptyList()
    val results = parallel(list) { c ->
      runCatching { ChannelRss.fetch(c.id) }.getOrNull()
        // YouTube's feed server fails now and then; the channel page still works.
        ?: runCatching { fromChannelPage(c) }.getOrNull()
    }
    failedChannels = results.count { it == null }
    val newest = results.filterNotNull().flatMap { it.entries }
      .filter { !it.isShort }
      .distinctBy { it.item.id }
      .sortedByDescending { it.publishedEpochSec }
      .take(SIZE)
    val api = details ?: return newest.map { it.item }
    val byId = runCatching { api(newest.map { it.item.id }) }.getOrNull() ?: return newest.map { it.item }
    return newest.mapNotNull { e -> byId[e.item.id] }.filter { v -> v.isLive || v.durationSec > SHORTS_MAX_SEC }
  }

  private fun fromChannelPage(c: Channel) = ChannelRss.Feed(
    c.title,
    YouTube.channelLatest(c.id).take(15).map { (item, published) -> ChannelRss.Entry(item, published, isShort = false) },
  )

  companion object {
    const val PAGE_URL = "hdrtube:feed"
    private const val PAGE = 40
    private const val SIZE = 200
    private const val SHORTS_MAX_SEC = 60
  }
}

/** Runs [f] over [items] on a small thread pool, keeping order. */
internal fun <T, R> parallel(items: List<T>, threads: Int = 8, f: (T) -> R): List<R> {
  if (items.isEmpty()) return emptyList()
  val pool = Executors.newFixedThreadPool(minOf(threads, items.size))
  return try {
    pool.invokeAll(items.map { Callable { f(it) } }).map { it.get() }
  } finally {
    pool.shutdown()
  }
}

/** A channel's public uploads feed: youtube.com/feeds/videos.xml?channel_id=… */
object ChannelRss {
  data class Entry(val item: VideoItem, val publishedEpochSec: Long, val isShort: Boolean)
  data class Feed(val channelTitle: String, val entries: List<Entry>)

  private val ENTRY = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
  private val FEED_TITLE = Regex("<title>([^<]*)</title>")
  private val VIDEO_ID = Regex("<yt:videoId>([^<]+)</yt:videoId>")
  private val CHANNEL_ID = Regex("<yt:channelId>([^<]+)</yt:channelId>")
  private val PUBLISHED = Regex("<published>([^<]+)</published>")
  private val AUTHOR = Regex("<author>\\s*<name>([^<]*)</name>")
  private val LINK = Regex("<link rel=\"alternate\" href=\"([^\"]+)\"")
  private val VIEWS = Regex("<media:statistics views=\"(\\d+)\"")

  /** YouTube's feed server answers 5xx now and then; a retry usually works. */
  fun fetch(channelId: String): Feed {
    var last: Exception? = null
    for (attempt in 0 until 3) {
      if (attempt > 0) Thread.sleep(400L * attempt)
      val req = Request.Builder()
        .url("https://www.youtube.com/feeds/videos.xml?channel_id=$channelId")
        .header("User-Agent", Http.BROWSER_UA)
        .build()
      try {
        Http.client.newCall(req).execute().use { resp ->
          if (resp.isSuccessful) return parse(resp.body?.string().orEmpty())
          if (resp.code == 404) return Feed("", emptyList()) // channel gone or has no uploads
          last = java.io.IOException("HTTP ${resp.code}")
        }
      } catch (e: java.io.IOException) {
        last = e
      }
    }
    throw last ?: java.io.IOException("feed failed")
  }

  fun parse(xml: String): Feed {
    val head = xml.substringBefore("<entry>")
    val channelTitle = FEED_TITLE.find(head)?.groupValues?.get(1)?.let(::unescape).orEmpty()
    val entries = ENTRY.findAll(xml).mapNotNull { m ->
      val body = m.groupValues[1]
      val id = VIDEO_ID.find(body)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
      val published = PUBLISHED.find(body)?.groupValues?.get(1)?.trim()
        ?.let { runCatching { OffsetDateTime.parse(it).toEpochSecond() }.getOrNull() } ?: 0L
      val link = LINK.find(body)?.groupValues?.get(1).orEmpty()
      val channelId = CHANNEL_ID.find(body)?.groupValues?.get(1)?.trim()
      Entry(
        VideoItem(
          id = id,
          title = FEED_TITLE.find(body)?.groupValues?.get(1)?.let(::unescape).orEmpty(),
          channel = AUTHOR.find(body)?.groupValues?.get(1)?.let(::unescape).orEmpty(),
          durationSec = 0,
          // The feed's own thumbnail is 4:3 with black bars; recent uploads
          // all have the 16:9 one.
          thumbnailUrl = "https://i.ytimg.com/vi/$id/hq720.jpg",
          views = VIEWS.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L,
          isLive = false,
          channelUrl = channelId?.let { "https://www.youtube.com/channel/$it" },
        ),
        published,
        isShort = link.contains("/shorts/"),
      )
    }.toList()
    return Feed(channelTitle, entries)
  }

  private fun unescape(s: String) = s
    .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}

/** Titles and thumbnails for bare video ids, without the API: YouTube's oEmbed endpoint. */
object VideoLookup {
  fun items(ids: List<String>): List<VideoItem> = parallel(ids) { id -> runCatching { one(id) }.getOrNull() }.filterNotNull()

  private fun one(id: String): VideoItem? {
    val req = Request.Builder()
      .url("https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v=$id")
      .header("User-Agent", Http.BROWSER_UA)
      .build()
    Http.client.newCall(req).execute().use { resp ->
      val thumb = "https://i.ytimg.com/vi/$id/mqdefault.jpg" // 16:9, exists for every video
      // 401: the uploader turned embedding off; the video still exists and plays.
      if (resp.code == 401) return VideoItem(id, "YouTube video $id", "", 0, thumb, 0, false)
      if (!resp.isSuccessful) return null // deleted or private
      val json = JsonParser.`object`().from(resp.body?.string().orEmpty())
      return VideoItem(
        id = id,
        title = json.getString("title", ""),
        channel = json.getString("author_name", ""),
        durationSec = 0,
        thumbnailUrl = thumb,
        views = 0,
        isLive = false,
        channelUrl = json.getString("author_url"),
      )
    }
  }
}
