package app.hdrtube.library

import app.hdrtube.account.Channel
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser

/** What a set of uploaded files and pasted links contains, before any network lookups. */
data class ImportBatch(
  /** Channels with a known id (title may be blank). */
  val channels: List<Channel> = emptyList(),
  /** Channel links that need a lookup to find the id (@handles, /c/, /user/). */
  val channelUrls: List<String> = emptyList(),
  /** Playlists with their video ids (Google Takeout). */
  val playlists: List<LocalPlaylist> = emptyList(),
  /** Public playlist ids from pasted links. */
  val playlistIds: List<String> = emptyList(),
) {
  val isEmpty get() = channels.isEmpty() && channelUrls.isEmpty() && playlists.isEmpty() && playlistIds.isEmpty()

  operator fun plus(o: ImportBatch) = ImportBatch(
    channels + o.channels, channelUrls + o.channelUrls, playlists + o.playlists, playlistIds + o.playlistIds,
  )

  fun distinct() = ImportBatch(
    channels.distinctBy { it.id }, channelUrls.distinct(),
    playlists.distinctBy { it.title }, playlistIds.distinct(),
  )
}

/**
 * Reads the formats people already have their subscriptions in:
 *  - Google Takeout: subscriptions.csv and the playlists/ CSVs (both the
 *    current "<name>-videos.csv" layout and the older one with a metadata block);
 *  - NewPipe's subscriptions export (JSON) and FreeTube's (JSON lines);
 *  - pasted channel, @handle and playlist links, one or more per line.
 */
object ImportParser {
  private val CHANNEL_ID = Regex("""(?<![A-Za-z0-9_-])UC[A-Za-z0-9_-]{22}(?![A-Za-z0-9_-])""")
  private val PLAYLIST_PARAM = Regex("""[?&]list=([A-Za-z0-9_-]{10,})""")
  private val CHANNEL_PATH = Regex("""(?:https?://)?(?:www\.|m\.)?youtube\.com/((?:@|c/|user/)[^\s/?#&"]+)""")
  private val BARE_HANDLE = Regex("""^@[A-Za-z0-9._-]{3,30}$""")

  /** One uploaded file (already unzipped by the upload page). */
  fun parseFile(name: String, text: String): ImportBatch {
    val body = text.removePrefix("\uFEFF")
    val lower = name.lowercase()
    return when {
      lower.endsWith(".csv") -> parseCsvFile(name, body)
      lower.endsWith(".json") || lower.endsWith(".db") || body.trimStart().startsWith("{") || body.trimStart().startsWith("[") ->
        parseJson(body)
      else -> parseLinks(body)
    }
  }

  // ---- CSV (Google Takeout) ------------------------------------------------

  fun parseCsvFile(name: String, text: String): ImportBatch {
    val rows = parseCsv(text)
    // A playlist file has a "Video ID" column. Check that first: the older
    // playlist layout also has a "Channel Id" column in its metadata block.
    val videoHeader = rows.indexOfFirst { r -> r.any { it.trim().equals("video id", ignoreCase = true) } }
    if (videoHeader >= 0) {
      val col = rows[videoHeader].indexOfFirst { it.trim().equals("video id", ignoreCase = true) }
      val ids = rows.drop(videoHeader + 1).mapNotNull { it.getOrNull(col)?.trim() }
        .filter { VIDEO_ID.matches(it) }
      // Older layout: "Title" in the metadata block above the videos.
      val metaTitle = if (videoHeader >= 2) {
        val t = rows[0].indexOfFirst { it.trim().equals("title", ignoreCase = true) }
        rows[1].getOrNull(t)?.trim()?.takeIf { t >= 0 && it.isNotEmpty() }
      } else null
      val title = metaTitle ?: playlistNameFromFile(name)
      return if (ids.isEmpty()) ImportBatch() else ImportBatch(playlists = listOf(LocalPlaylist(title, ids)))
    }
    val chHeader = rows.indexOfFirst { r -> r.any { it.trim().equals("channel id", ignoreCase = true) } }
    if (chHeader >= 0) {
      val header = rows[chHeader].map { it.trim().lowercase() }
      val idCol = header.indexOf("channel id")
      val titleCol = header.indexOf("channel title")
      val channels = rows.drop(chHeader + 1).mapNotNull { r ->
        val id = r.getOrNull(idCol)?.trim()?.takeIf { CHANNEL_ID.matches(it) } ?: return@mapNotNull null
        Channel(id, r.getOrNull(titleCol)?.trim().orEmpty())
      }
      return ImportBatch(channels = channels)
    }
    return ImportBatch()
  }

  /** "Takeout/YouTube and YouTube Music/playlists/Watch later-videos.csv" -> "Watch later". */
  fun playlistNameFromFile(path: String): String =
    path.substringAfterLast('/').substringAfterLast('\\')
      .removeSuffix(".csv").removeSuffix(".CSV")
      .removeSuffix("-videos")
      .ifBlank { "Imported playlist" }

  /** RFC 4180 CSV: quoted fields, doubled quotes, newlines inside quotes. */
  fun parseCsv(text: String): List<List<String>> {
    val rows = ArrayList<List<String>>()
    var row = ArrayList<String>()
    val field = StringBuilder()
    var quoted = false
    var i = 0
    while (i < text.length) {
      val c = text[i]
      if (quoted) {
        if (c == '"') {
          if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ } else quoted = false
        } else field.append(c)
      } else when (c) {
        '"' -> quoted = true
        ',' -> { row.add(field.toString()); field.setLength(0) }
        '\r' -> {}
        '\n' -> { row.add(field.toString()); field.setLength(0); rows.add(row); row = ArrayList() }
        else -> field.append(c)
      }
      i++
    }
    if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
    return rows.filter { r -> r.any { it.isNotBlank() } }
  }

  // ---- JSON (NewPipe, FreeTube) --------------------------------------------

  fun parseJson(text: String): ImportBatch {
    val roots = runCatching { listOf(JsonParser.any().from(text)) }.getOrElse {
      // FreeTube's .db files are one JSON object per line.
      text.lineSequence().filter { it.isNotBlank() }
        .mapNotNull { runCatching { JsonParser.any().from(it) }.getOrNull() }.toList()
    }
    val out = ArrayList<Channel>()
    val urls = ArrayList<String>()
    for (r in roots) walk(r, out, urls)
    return ImportBatch(channels = out, channelUrls = urls)
  }

  /**
   * Any object that names a channel: NewPipe {"service_id":0,"url":…,"name":…},
   * FreeTube {"id":"UC…","name":…}. Other services in a NewPipe export are skipped.
   */
  private fun walk(v: Any?, out: MutableList<Channel>, urls: MutableList<String>) {
    when (v) {
      is JsonArray -> for (x in v) walk(x, out, urls)
      is JsonObject -> {
        val service = v["service_id"]
        val isYouTube = service == null || (service as? Number)?.toInt() == 0
        val ref = listOf("url", "id", "channelId").firstNotNullOfOrNull { v.getString(it) }
        val name = listOf("name", "title", "channelName").firstNotNullOfOrNull { v.getString(it) }.orEmpty()
        if (isYouTube && ref != null && name.isNotEmpty()) {
          val id = CHANNEL_ID.find(ref)?.value
          if (id != null) out += Channel(id, name)
          else CHANNEL_PATH.find(ref)?.let { urls += "https://www.youtube.com/" + it.groupValues[1] }
        }
        for (x in v.values) if (x is JsonArray || x is JsonObject) walk(x, out, urls)
      }
    }
  }

  // ---- Pasted links --------------------------------------------------------

  fun parseLinks(text: String): ImportBatch {
    val channels = ArrayList<Channel>()
    val urls = ArrayList<String>()
    val lists = ArrayList<String>()
    for (token in text.split(Regex("""[\s,]+""")).filter { it.isNotBlank() }) {
      val t = token.trim().trim('<', '>', '"', '\'')
      val list = PLAYLIST_PARAM.find(t)?.groupValues?.get(1)
      when {
        list != null -> if (list !in PRIVATE_LISTS) lists += list
        t.startsWith("PL") && PLAYLIST_ID.matches(t) -> lists += t
        CHANNEL_ID.containsMatchIn(t) && !t.contains("watch?") -> channels += Channel(CHANNEL_ID.find(t)!!.value, "")
        CHANNEL_PATH.containsMatchIn(t) -> urls += "https://www.youtube.com/" + CHANNEL_PATH.find(t)!!.groupValues[1]
        BARE_HANDLE.matches(t) -> urls += "https://www.youtube.com/$t"
      }
    }
    return ImportBatch(channels = channels, channelUrls = urls, playlistIds = lists)
  }

  /** Watch later, Liked videos: only the signed-in owner can read these. */
  private val PRIVATE_LISTS = setOf("WL", "LL", "LM")
  private val PLAYLIST_ID = Regex("""^PL[A-Za-z0-9_-]{14,}$""")
  private val VIDEO_ID = Regex("""^[A-Za-z0-9_-]{11}$""")
}
