package app.hdrtube.library

import android.content.Context
import app.hdrtube.account.Channel
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.io.File

/**
 * A playlist kept on the device. Either a list of video ids (imported from
 * Google Takeout, so it can hold private lists such as Watch later) or a
 * public YouTube playlist looked up by id each time it is opened.
 */
data class LocalPlaylist(val title: String, val videoIds: List<String> = emptyList(), val remoteId: String? = null) {
  val key get() = remoteId ?: "local:$title"
}

/**
 * Subscriptions and playlists stored on the device, for people who don't sign
 * in. Saved as JSON in the app's private storage. Thread-safe.
 */
class Library private constructor(private val file: File) {
  private val lock = Any()
  private var channels: List<Channel> = emptyList()
  private var playlists: List<LocalPlaylist> = emptyList()

  /** Bumped on every change, so screens can tell when to refresh. */
  @Volatile var version = 0
    private set

  init {
    runCatching { load() }
  }

  fun channels(): List<Channel> = synchronized(lock) { channels }
  fun playlists(): List<LocalPlaylist> = synchronized(lock) { playlists }
  fun isSubscribed(channelId: String) = synchronized(lock) { channels.any { it.id == channelId } }

  /** Adds channels (skipping ones already there); returns how many were new. */
  fun addChannels(add: List<Channel>): Int = synchronized(lock) {
    val have = channels.associateBy { it.id }.toMutableMap()
    var added = 0
    for (c in add) {
      val old = have[c.id]
      if (old == null) added++
      // Keep a known title over a blank one.
      if (old == null || old.title.isBlank()) have[c.id] = c
    }
    channels = have.values.sortedBy { it.title.lowercase() }
    save()
    added
  }

  fun removeChannel(id: String) = synchronized(lock) {
    channels = channels.filter { it.id != id }
    save()
  }

  /** Adds or replaces (same title, or same public playlist) playlists; returns how many were new. */
  fun putPlaylists(add: List<LocalPlaylist>): Int = synchronized(lock) {
    val map = LinkedHashMap<String, LocalPlaylist>()
    for (p in playlists) map[p.key] = p
    var added = 0
    for (p in add) {
      if (map.put(p.key, p) == null) added++
    }
    playlists = map.values.toList()
    save()
    added
  }

  fun removePlaylist(key: String) = synchronized(lock) {
    playlists = playlists.filter { it.key != key }
    save()
  }

  fun clear() = synchronized(lock) {
    channels = emptyList()
    playlists = emptyList()
    save()
  }

  private fun load() {
    if (!file.exists()) return
    val json = JsonParser.`object`().from(file.readText())
    val ch = json.getArray("channels") ?: JsonArray()
    channels = (0 until ch.size).mapNotNull { ch.getObject(it) }
      .mapNotNull { o -> o.getString("id")?.let { Channel(it, o.getString("title", "")) } }
    val pl = json.getArray("playlists") ?: JsonArray()
    playlists = (0 until pl.size).mapNotNull { pl.getObject(it) }.map { o ->
      val ids = o.getArray("ids") ?: JsonArray()
      LocalPlaylist(o.getString("title", ""), (0 until ids.size).mapNotNull { ids.getString(it) }, o.getString("remote"))
    }
  }

  private fun save() {
    version++
    val json = JsonObject()
    json["channels"] = JsonArray().apply {
      for (c in channels) add(JsonObject().apply { put("id", c.id); put("title", c.title) })
    }
    json["playlists"] = JsonArray().apply {
      for (p in playlists) add(JsonObject().apply {
        put("title", p.title)
        if (p.remoteId != null) put("remote", p.remoteId)
        put("ids", JsonArray().apply { addAll(p.videoIds) })
      })
    }
    val tmp = File(file.path + ".tmp")
    tmp.writeText(JsonWriter.string(json))
    tmp.renameTo(file)
  }

  companion object {
    @Volatile private var instance: Library? = null

    fun get(context: Context): Library =
      instance ?: synchronized(this) {
        instance ?: Library(File(context.applicationContext.filesDir, "library.json")).also { instance = it }
      }
  }
}
