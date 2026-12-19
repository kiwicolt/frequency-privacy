package app.hdrtube.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.hdrtube.R
import app.hdrtube.account.YouTubeAccount
import app.hdrtube.account.Channel
import app.hdrtube.account.YouTubeApi
import app.hdrtube.library.Library
import app.hdrtube.library.SubscriptionFeed
import app.hdrtube.library.VideoLookup
import app.hdrtube.util.ImageLoader
import app.hdrtube.util.Prefs
import app.hdrtube.yt.ListPage
import app.hdrtube.yt.VideoItem
import app.hdrtube.yt.YouTube
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.Page
import java.util.Locale

/** Browse screen: search, kiosks and a grid of results, all D-pad friendly. */
class MainActivity : ComponentActivity() {
  private lateinit var prefs: Prefs
  private lateinit var search: EditText
  private lateinit var hdrOnly: CheckBox
  private lateinit var status: TextView
  private lateinit var progress: ProgressBar
  private lateinit var grid: RecyclerView
  private lateinit var shortcuts: LinearLayout
  private lateinit var account: YouTubeAccount
  private val api by lazy { YouTubeApi(account) }
  private lateinit var library: Library
  private var shownSignedIn: Boolean? = null
  private var shownLibrary = -1
  private val adapter = VideoAdapter({ openVideo(it.id) }, { showVideoMenu(it) })

  private var loader: (suspend (Page?) -> ListPage)? = null
  private var nextPage: Page? = null
  private var loadJob: Job? = null

  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    prefs = Prefs(this)
    account = YouTubeAccount(this)
    library = Library.get(this)

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(32), dp(20), dp(32), 0)
    }
    val top = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    top.addView(TextView(this).apply {
      text = getString(R.string.app_name)
      setTextColor(Color.WHITE)
      textSize = 26f
      setPadding(0, 0, dp(24), 0)
    })
    search = EditText(this).apply {
      hint = "Search YouTube"
      setHintTextColor(0x99FFFFFF.toInt())
      setTextColor(Color.WHITE)
      isSingleLine = true
      inputType = InputType.TYPE_CLASS_TEXT
      imeOptions = EditorInfo.IME_ACTION_SEARCH
      setOnEditorActionListener { _, actionId, event ->
        if (actionId == EditorInfo.IME_ACTION_SEARCH ||
          (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
        ) {
          doSearch(); true
        } else false
      }
    }
    top.addView(search, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    hdrOnly = CheckBox(this).apply {
      text = "HDR only"
      setTextColor(Color.WHITE)
      isChecked = prefs.hdrOnlySearch
      setOnCheckedChangeListener { _, c -> prefs.hdrOnlySearch = c }
    }
    top.addView(hdrOnly)
    top.addView(button("Search") { doSearch() })
    root.addView(top)

    // Shortcuts row
    shortcuts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    buildShortcuts()
    root.addView(HorizontalScrollView(this).apply { 
      addView(shortcuts)
      // Show that the row continues past the screen edge.
      isHorizontalFadingEdgeEnabled = true
      setFadingEdgeLength(dp(48))
    })

    val statusRow = FrameLayout(this)
    status = TextView(this).apply { setTextColor(0xCCFFFFFF.toInt()); textSize = 16f; setPadding(0, dp(8), 0, dp(8)) }
    progress = ProgressBar(this).apply { visibility = View.GONE }
    statusRow.addView(status)
    statusRow.addView(progress, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.END or Gravity.CENTER_VERTICAL))
    root.addView(statusRow)

    grid = RecyclerView(this).apply {
      layoutManager = GridLayoutManager(this@MainActivity, 4)
      adapter = this@MainActivity.adapter
      clipToPadding = false
      setPadding(0, 0, 0, dp(32))
      addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
          val lm = rv.layoutManager as GridLayoutManager
          if (lm.findLastVisibleItemPosition() >= this@MainActivity.adapter.itemCount - 8) loadMore()
        }
      })
    }
    root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    setContentView(root)

    intent?.data?.toString()?.let { YouTube.parseVideoId(it) }?.let { openVideo(it) }
    showHome()
  }

  private val hasSubscriptions get() = account.isSignedIn || library.channels().isNotEmpty()

  private fun showHome() = if (hasSubscriptions) showSubscriptions() else showHdrShowcase()

  override fun onResume() {
    super.onResume()
    // Coming back from the Account or My subscriptions screen with changes.
    if (shownSignedIn != null && (shownSignedIn != account.isSignedIn || shownLibrary != library.version)) {
      val had = shownSubscriptions
      buildShortcuts()
      if (had != hasSubscriptions || status.text.startsWith("Subscriptions")) showHome()
    }
  }

  private var shownSubscriptions = false

  private fun buildShortcuts() {
    val signedIn = account.isSignedIn
    shownSignedIn = signedIn
    shownLibrary = library.version
    shownSubscriptions = hasSubscriptions
    shortcuts.removeAllViews()
    val openAccount = { startActivity(Intent(this, AccountActivity::class.java)) }
    val openLibrary = { startActivity(Intent(this, LibraryActivity::class.java)) }
    // Google sign-in only when this build carries an OAuth client: without one
    // it would ask users to create their own in Google Cloud.
    val canSignIn = account.hasBuiltInClient || account.isConfigured
    // Nothing added yet: the way to add subscriptions goes first so it's
    // visible on narrow (phone) screens.
    if (!hasSubscriptions) {
      shortcuts.addView(button("Add subscriptions") { openLibrary() })
      if (canSignIn) shortcuts.addView(button("Sign in") { openAccount() })
    } else {
      shortcuts.addView(button("Subscriptions") { showSubscriptions() })
    }
    if (signedIn) shortcuts.addView(button("Liked") { showList("Liked videos") { p -> api.liked(p) } })
    if (signedIn || library.playlists().isNotEmpty()) shortcuts.addView(button("Playlists") { pickPlaylist() })
    shortcuts.addView(button("HDR showcase") { showHdrShowcase() })
    shortcuts.addView(button("Open URL / ID") { promptUrl() })
    for (k in runCatching { YouTube.kiosks() }.getOrDefault(emptyList())) {
      shortcuts.addView(button(k.title) { showList(k.title) { p -> YouTube.kiosk(k.id, p) } })
    }
    if (hasSubscriptions) shortcuts.addView(button("My subscriptions") { openLibrary() })
    if (signedIn || (hasSubscriptions && canSignIn)) shortcuts.addView(button(if (signedIn) "Account" else "Sign in") { openAccount() })
    shortcuts.addView(button("Settings") { startActivity(Intent(this, SettingsActivity::class.java)) })
    shortcuts.addView(button("Diagnostics") { startActivity(Intent(this, DiagnosticsActivity::class.java)) })
  }

  private fun showHdrShowcase() = showList("HDR showcase") { YouTube.search("HDR 4K 60fps", true, it) }

  private fun showSubscriptions() {
    status.text = "Subscriptions  ·  checking your channels for new uploads…"
    val signedIn = account.isSignedIn
    val feed = SubscriptionFeed(
      channels = {
        val local = library.channels()
        if (!signedIn) local
        else runCatching { api.subscriptions() + local }.getOrElse { if (local.isEmpty()) throw it else local }
      },
      details = if (signedIn) { ids -> api.videos(ids) } else null,
    )
    showList("Subscriptions") { p -> feed.page(p) }
  }

  /** Long-press OK (or Menu) on a video: play it, its channel, subscribe. */
  private fun showVideoMenu(v: VideoItem) {
    val url = v.channelUrl
    val name = v.channel.ifBlank { "this channel" }
    val knownId = YouTube.channelIdIn(url)
    val subscribed = knownId != null && library.isSubscribed(knownId)
    val actions = ArrayList<Pair<String, () -> Unit>>()
    actions += "Play" to { openVideo(v.id) }
    if (url != null) {
      actions += "More from $name" to { showList(name, YouTube.channelVideos(url)) }
      actions += if (subscribed) "Unsubscribe from $name" to { library.removeChannel(knownId!!); afterLibraryChange("Removed $name") }
      else "Subscribe to $name" to { subscribe(url, v.channel) }
    }
    AlertDialog.Builder(this)
      .setTitle(v.title)
      .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
      .show()
  }

  private fun subscribe(channelUrl: String, name: String) {
    lifecycleScope.launch {
      val ch = withContext(Dispatchers.IO) {
        runCatching {
          YouTube.channelIdIn(channelUrl)?.let { Channel(it, name) } ?: YouTube.resolveChannel(channelUrl)
        }
      }.getOrElse {
        Toast.makeText(this@MainActivity, "Couldn't find that channel: ${it.message}", Toast.LENGTH_SHORT).show()
        return@launch
      }
      library.addChannels(listOf(ch))
      afterLibraryChange("Subscribed to ${ch.title.ifBlank { name }} on this TV")
    }
  }

  private fun afterLibraryChange(message: String) {
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    // Keep the current list; just update the buttons.
    buildShortcuts()
  }

  private class PlaylistEntry(val label: String, val title: String, val source: suspend (Page?) -> ListPage)

  private fun pickPlaylist() {
    progress.visibility = View.VISIBLE
    val signedIn = account.isSignedIn
    lifecycleScope.launch {
      val entries = ArrayList<PlaylistEntry>()
      for (pl in library.playlists()) {
        entries += if (pl.remoteId != null) {
          val id = pl.remoteId
          PlaylistEntry(pl.title, pl.title) { p -> YouTube.playlist(id, p) }
        } else {
          PlaylistEntry("${pl.title}  (${pl.videoIds.size})", pl.title) { p -> localPlaylistPage(pl.videoIds, p, signedIn) }
        }
      }
      var error: Throwable? = null
      if (signedIn) {
        val result = withContext(Dispatchers.IO) { runCatching { api.playlists() } }
        result.getOrElse { error = it; emptyList() }.forEach { pl ->
          entries += PlaylistEntry("${pl.title}  (${pl.count})", pl.title) { p -> api.playlistVideos(pl.id, p) }
        }
      }
      progress.visibility = View.GONE
      if (entries.isEmpty()) {
        val e = error
        if (e != null) status.text = "Playlists  ·  error: ${e.message ?: e.javaClass.simpleName}"
        else Toast.makeText(this@MainActivity, "You have no playlists.", Toast.LENGTH_SHORT).show()
        return@launch
      }
      AlertDialog.Builder(this@MainActivity)
        .setTitle("Your playlists")
        .setItems(entries.map { it.label }.toTypedArray()) { _, i -> showList(entries[i].title, entries[i].source) }
        .show()
    }
  }

  /** A page of an imported playlist: 40 ids at a time, looked up for titles. */
  private fun localPlaylistPage(ids: List<String>, page: Page?, signedIn: Boolean): ListPage {
    val offset = page?.id?.toIntOrNull() ?: 0
    val slice = ids.subList(minOf(offset, ids.size), minOf(offset + 40, ids.size))
    val items = if (signedIn) {
      runCatching { api.videos(slice).let { m -> slice.mapNotNull { m[it] } } }.getOrNull() ?: VideoLookup.items(slice)
    } else VideoLookup.items(slice)
    val end = offset + slice.size
    return ListPage(items, if (end < ids.size) Page("hdrtube:local", end.toString()) else null)
  }

  private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    setTextColor(Color.WHITE)
    background = getDrawable(R.drawable.button_bg)
    setPadding(dp(18), 0, dp(18), 0)
    setOnClickListener { onClick() }
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
      setMargins(dp(6), dp(6), dp(6), dp(6))
    }
  }

  private fun doSearch() {
    val q = search.text.toString().trim()
    if (q.isEmpty()) return
    val hdr = hdrOnly.isChecked
    showList("Search: $q" + if (hdr) " (HDR)" else "") { YouTube.search(q, hdr, it) }
  }

  private fun promptUrl() {
    val input = EditText(this).apply { hint = "https://youtu.be/… or video id"; isSingleLine = true }
    AlertDialog.Builder(this)
      .setTitle("Play a YouTube link")
      .setView(input)
      .setPositiveButton("Play") { _, _ ->
        val id = YouTube.parseVideoId(input.text.toString())
        if (id != null) openVideo(id) else Toast.makeText(this, "Not a YouTube link", Toast.LENGTH_SHORT).show()
      }
      .setNegativeButton("Cancel", null)
      .show()
  }

  private fun showList(title: String, source: suspend (Page?) -> ListPage) {
    loader = { p -> withContext(Dispatchers.IO) { source(p) } }
    nextPage = null
    adapter.items.clear()
    adapter.notifyDataSetChanged()
    if (!status.text.startsWith(title)) status.text = title
    load(null, title)
  }

  private fun loadMore() {
    val p = nextPage ?: return
    if (loadJob?.isActive == true) return
    load(p, status.text.toString())
  }

  private fun load(page: Page?, title: String) {
    val l = loader ?: return
    loadJob?.cancel()
    progress.visibility = View.VISIBLE
    loadJob = lifecycleScope.launch {
      try {
        val result = l(page)
        nextPage = result.next
        val start = adapter.items.size
        adapter.items.addAll(result.items)
        adapter.notifyItemRangeInserted(start, result.items.size)
        status.text = "$title  ·  ${adapter.items.size} videos"
        if (page == null) grid.post { grid.getChildAt(0)?.requestFocus() }
      } catch (e: Exception) {
        status.text = "$title  ·  error: ${e.message ?: e.javaClass.simpleName}"
      } finally {
        progress.visibility = View.GONE
      }
    }
  }

  private fun openVideo(id: String) = startActivity(PlayerActivity.intent(this, id))

  /** Menu on a focused video opens its menu, like holding OK. */
  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.keyCode == KeyEvent.KEYCODE_MENU) {
      val item = currentFocus?.let { grid.findContainingItemView(it) }?.tag as? VideoItem
      if (item != null) {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showVideoMenu(item)
        return true
      }
    }
    return super.dispatchKeyEvent(event)
  }
}

private class VideoAdapter(val onClick: (VideoItem) -> Unit, val onMenu: (VideoItem) -> Unit) : RecyclerView.Adapter<VideoAdapter.Holder>() {
  val items = ArrayList<VideoItem>()

  class Holder(val root: LinearLayout, val thumb: ImageView, val title: TextView, val meta: TextView) :
    RecyclerView.ViewHolder(root)

  override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
    val c = parent.context
    val d = c.resources.displayMetrics.density
    val root = LinearLayout(c).apply {
      orientation = LinearLayout.VERTICAL
      isFocusable = true
      isFocusableInTouchMode = true
      background = c.getDrawable(R.drawable.card_bg)
      setPadding((6 * d).toInt(), (6 * d).toInt(), (6 * d).toInt(), (10 * d).toInt())
      layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        setMargins((8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
      }
      setOnFocusChangeListener { v, has -> v.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f).setDuration(120).start() }
    }
    val thumb = ImageView(c).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      setBackgroundColor(0xFF000000.toInt())
    }
    root.addView(thumb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (150 * d).toInt()))
    val title = TextView(c).apply { setTextColor(Color.WHITE); textSize = 15f; maxLines = 2; setPadding(0, (6 * d).toInt(), 0, 0) }
    val meta = TextView(c).apply { setTextColor(0x99FFFFFF.toInt()); textSize = 12f; maxLines = 1 }
    root.addView(title)
    root.addView(meta)
    return Holder(root, thumb, title, meta)
  }

  override fun onBindViewHolder(h: Holder, position: Int) {
    val v = items[position]
    h.title.text = v.title
    val dur = if (v.isLive) "LIVE" else if (v.durationSec > 0) formatDuration(v.durationSec) else ""
    h.meta.text = listOf(v.channel, dur, if (v.views > 0) "${compact(v.views)} views" else "")
      .filter { it.isNotEmpty() }.joinToString("  ·  ")
    ImageLoader.load(h.thumb, v.thumbnailUrl)
    h.root.setOnClickListener { onClick(v) }
    // Holding OK on a TV remote is a long click; Menu works too.
    h.root.setOnLongClickListener { onMenu(v); true }
    h.root.tag = v // for the Menu key (MainActivity.dispatchKeyEvent)
  }

  override fun getItemCount() = items.size

  private fun formatDuration(s: Long) =
    if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)

  private fun compact(n: Long) = when {
    n >= 1_000_000_000 -> String.format(Locale.US, "%.1fB", n / 1e9)
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1e6)
    n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1e3)
    else -> n.toString()
  }
}
