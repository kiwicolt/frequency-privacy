package app.hdrtube.account

import app.hdrtube.net.Http
import app.hdrtube.yt.ListPage
import app.hdrtube.yt.VideoItem
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.schabi.newpipe.extractor.Page
import java.time.Duration

data class Channel(val id: String, val title: String)
data class Playlist(val id: String, val title: String, val count: Int)

/**
 * The signed-in user's YouTube data through the official YouTube Data API v3.
 * Every call blocks; run them off the main thread.
 *
 * Quota (10,000 units a day by default): every list call here costs 1 unit.
 * The subscription feed takes uploads from each channel's public RSS feed,
 * which costs none, so a feed refresh is about (subscriptions / 50) + 4 units.
 */
class YouTubeApi(
  private val accessToken: () -> String,
  private val invalidateToken: () -> Unit = {},
) {
  constructor(account: YouTubeAccount) : this(account::accessToken, account::invalidateAccessToken)

  // ---- Account -------------------------------------------------------------

  fun myChannelTitle(): String =
    get("channels", "part" to "snippet", "mine" to "true")
      .getArray("items").getObject(0).getObject("snippet").getString("title", "")

  // ---- Subscriptions (the feed itself is library.SubscriptionFeed) -------

  fun subscriptions(): List<Channel> {
    val out = ArrayList<Channel>()
    var token: String? = null
    do {
      val json = get("subscriptions", "part" to "snippet", "mine" to "true", "maxResults" to "50",
        "order" to "alphabetical", "pageToken" to token)
      for (s in json.getArray("items").objects()) {
        val sn = s.getObject("snippet")
        val id = sn.getObject("resourceId").getString("channelId") ?: continue
        out += Channel(id, sn.getString("title", ""))
      }
      token = json.getString("nextPageToken")
    } while (token != null && out.size < MAX_SUBSCRIPTIONS)
    return out
  }

  // ---- Liked videos and playlists -----------------------------------------

  fun liked(page: Page?): ListPage {
    val json = get("videos", "part" to "snippet,contentDetails,statistics", "myRating" to "like",
      "maxResults" to "50", "pageToken" to page?.id)
    val items = json.getArray("items").objects().mapNotNull { toVideoItem(it) }
    return ListPage(items, json.getString("nextPageToken")?.let { Page(LIKED_PAGE_URL, it) })
  }

  fun playlists(): List<Playlist> {
    val out = ArrayList<Playlist>()
    var token: String? = null
    do {
      val json = get("playlists", "part" to "snippet,contentDetails", "mine" to "true",
        "maxResults" to "50", "pageToken" to token)
      for (p in json.getArray("items").objects()) {
        out += Playlist(p.getString("id"), p.getObject("snippet").getString("title", ""),
          p.getObject("contentDetails").getInt("itemCount", 0))
      }
      token = json.getString("nextPageToken")
    } while (token != null && out.size < 500)
    return out
  }

  fun playlistVideos(playlistId: String, page: Page?): ListPage {
    val json = get("playlistItems", "part" to "contentDetails", "playlistId" to playlistId,
      "maxResults" to "50", "pageToken" to page?.id)
    val ids = json.getArray("items").objects().mapNotNull { it.getObject("contentDetails").getString("videoId") }
    val details = videos(ids)
    return ListPage(ids.mapNotNull { details[it] }, json.getString("nextPageToken")?.let { Page(playlistId, it) })
  }

  /** videos.list for up to any number of ids, 50 per call (1 unit each). */
  fun videos(ids: List<String>): Map<String, VideoItem> {
    val out = HashMap<String, VideoItem>()
    for (chunk in ids.chunked(50)) {
      val json = get("videos", "part" to "snippet,contentDetails,statistics", "id" to chunk.joinToString(","),
        "maxResults" to "50")
      for (v in json.getArray("items").objects()) toVideoItem(v)?.let { out[it.id] = it }
    }
    return out
  }

  // ---- Plumbing ------------------------------------------------------------

  private fun get(path: String, vararg params: Pair<String, String?>): JsonObject {
    val url = "$API/$path".toHttpUrl().newBuilder().apply {
      for ((k, v) in params) if (v != null) addQueryParameter(k, v)
    }.build()
    for (attempt in 0..1) {
      val req = Request.Builder().url(url).header("Authorization", "Bearer ${accessToken()}").build()
      Http.client.newCall(req).execute().use { resp ->
        val text = resp.body?.string().orEmpty()
        if (resp.code == 401 && attempt == 0) {
          invalidateToken()
          return@use
        }
        val json = runCatching { JsonParser.`object`().from(text) }.getOrNull()
        if (!resp.isSuccessful || json == null) throw AccountException(apiError(resp.code, json))
        return json
      }
    }
    throw AccountException("YouTube refused the sign-in (HTTP 401). Sign in again from Account.")
  }

  private fun apiError(code: Int, json: JsonObject?): String {
    val err = json?.getObject("error")
    val reason = err?.getArray("errors")?.objects()?.firstOrNull()?.getString("reason").orEmpty()
    val msg = err?.getString("message").orEmpty()
    return when {
      reason == "quotaExceeded" -> "Daily YouTube API quota used up. It resets at midnight Pacific time."
      reason == "accessNotConfigured" || msg.contains("has not been used", true) || msg.contains("disabled", true) ->
        "The YouTube Data API v3 isn't enabled in your Google Cloud project."
      msg.isNotEmpty() -> "YouTube API error $code: $msg"
      else -> "YouTube API error $code"
    }
  }

  companion object {
    private const val API = "https://www.googleapis.com/youtube/v3"
    const val LIKED_PAGE_URL = "hdrtube:liked"
    private const val MAX_SUBSCRIPTIONS = 1000

    private fun JsonArray.objects(): List<JsonObject> = (0 until size).mapNotNull { getObject(it) }

    /** A videos.list item to a grid entry, or null for upcoming premieres/streams. */
    internal fun toVideoItem(v: JsonObject): VideoItem? {
      val id = v.getString("id") ?: return null
      val sn = v.getObject("snippet")
      val live = sn.getString("liveBroadcastContent", "none")
      if (live == "upcoming") return null
      val thumbs = sn.getObject("thumbnails")
      val thumb = listOf("maxres", "standard", "high", "medium", "default")
        .firstNotNullOfOrNull { thumbs.getObject(it).getString("url") }
      val dur = runCatching { Duration.parse(v.getObject("contentDetails").getString("duration", "PT0S")).seconds }
        .getOrDefault(0L)
      return VideoItem(
        id = id,
        title = sn.getString("title", ""),
        channel = sn.getString("channelTitle", ""),
        durationSec = dur,
        thumbnailUrl = thumb,
        views = v.getObject("statistics").getString("viewCount")?.toLongOrNull() ?: 0L,
        isLive = live == "live",
        channelUrl = sn.getString("channelId")?.let { "https://www.youtube.com/channel/$it" },
      )
    }
  }
}
