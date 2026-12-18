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
import app.hdrtube.account.YouTubeApi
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
  private var shownSignedIn: Boolean? = null
  private val adapter = VideoAdapter { openVideo(it.id) }

  private var loader: (suspend (Page?) -> ListPage)? = null
  private var nextPage: Page? = null
  private var loadJob: Job? = null

  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    prefs = Prefs(this)
    account = YouTubeAccount(this)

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
    if (account.isSignedIn) showSubscriptions() else showHdrShowcase()
  }

  override fun onResume() {
    super.onResume()
    // Coming back from the Account screen after signing in or out.
    if (shownSignedIn != null && shownSignedIn != account.isSignedIn) {
      buildShortcuts()
      if (account.isSignedIn) showSubscriptions() else showHdrShowcase()
    }
  }

  private fun buildShortcuts() {
    val signedIn = account.isSignedIn
    shownSignedIn = signedIn
    shortcuts.removeAllViews()
    val openAccount = { startActivity(Intent(this, AccountActivity::class.java)) }
    // Signed out: "Sign in" goes first so it's visible on narrow (phone) screens.
    if (!signedIn) shortcuts.addView(button("Sign in") { openAccount() })
    if (signedIn) {
      shortcuts.addView(button("Subscriptions") { showSubscriptions() })
      shortcuts.addView(button("Liked") { showList("Liked videos") { p -> api.liked(p) } })
      shortcuts.addView(button("Playlists") { pickPlaylist() })
    }
    shortcuts.addView(button("HDR showcase") { showHdrShowcase() })
    shortcuts.addView(button("Open URL / ID") { promptUrl() })
    for (k in runCatching { YouTube.kiosks() }.getOrDefault(emptyList())) {
      shortcuts.addView(button(k.title) { showList(k.title) { p -> YouTube.kiosk(k.id, p) } })
    }
    if (signedIn) shortcuts.addView(button("Account") { openAccount() })
    shortcuts.addView(button("Settings") { startActivity(Intent(this, SettingsActivity::class.java)) })
    shortcuts.addView(button("Diagnostics") { startActivity(Intent(this, DiagnosticsActivity::class.java)) })
  }

  private fun showHdrShowcase() = showList("HDR showcase") { YouTube.search("HDR 4K 60fps", true, it) }

  private fun showSubscriptions() {
    status.text = "Subscriptions  ·  checking your channels for new uploads…"
    showList("Subscriptions") { p -> api.subscriptionFeed(p) }
  }

  private fun pickPlaylist() {
    progress.visibility = View.VISIBLE
    lifecycleScope.launch {
      val result = withContext(Dispatchers.IO) { runCatching { api.playlists() } }
      progress.visibility = View.GONE
      val lists = result.getOrElse {
        status.text = "Playlists  ·  error: ${it.message ?: it.javaClass.simpleName}"
        return@launch
      }
      if (lists.isEmpty()) {
        Toast.makeText(this@MainActivity, "You have no playlists.", Toast.LENGTH_SHORT).show()
        return@launch
      }
      AlertDialog.Builder(this@MainActivity)
        .setTitle("Your playlists")
        .setItems(lists.map { "${it.title}  (${it.count})" }.toTypedArray()) { _, i ->
          val pl = lists[i]
          showList(pl.title) { p -> api.playlistVideos(pl.id, p) }
        }
        .show()
    }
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
}

private class VideoAdapter(val onClick: (VideoItem) -> Unit) : RecyclerView.Adapter<VideoAdapter.Holder>() {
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
