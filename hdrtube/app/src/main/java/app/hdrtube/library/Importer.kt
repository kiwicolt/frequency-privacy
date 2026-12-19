package app.hdrtube.library

import app.hdrtube.account.Channel
import app.hdrtube.yt.YouTube

/** Looks up what an [ImportBatch] still needs from YouTube, then saves it to the [Library]. */
class Importer(private val library: Library) {
  /** Blocks (network); returns a one-line summary for the user. */
  fun apply(batch: ImportBatch): String {
    if (batch.isEmpty) return "Nothing to import found. Upload subscriptions.csv, a Takeout .zip, or paste channel links."
    val b = batch.distinct()
    var failed = 0

    // @handles and /c/ links: one page lookup each.
    val resolved = parallel(b.channelUrls, 4) { url -> runCatching { YouTube.resolveChannel(url) }.getOrNull() }
    failed += resolved.count { it == null }
    // Channel ids without a name (pasted links): the feed carries it.
    val named = parallel(b.channels) { c ->
      if (c.title.isNotBlank()) c
      else Channel(c.id, runCatching { ChannelRss.fetch(c.id).channelTitle }.getOrDefault(""))
    }
    val newChannels = library.addChannels(named + resolved.filterNotNull())

    val publicLists = parallel(b.playlistIds, 4) { id ->
      runCatching { LocalPlaylist(YouTube.playlistTitle(id), remoteId = id) }.getOrNull()
    }
    failed += publicLists.count { it == null }
    val lists = b.playlists + publicLists.filterNotNull()
    library.putPlaylists(lists)

    val parts = ArrayList<String>()
    val totalChannels = named.size + resolved.count { it != null }
    if (totalChannels > 0) parts += "$totalChannels channels ($newChannels new)"
    if (lists.isNotEmpty()) parts += "${lists.size} playlists"
    if (failed > 0) parts += "$failed links not found"
    return if (parts.isEmpty()) "Nothing could be imported." else "Imported " + parts.joinToString(", ") + "."
  }
}
