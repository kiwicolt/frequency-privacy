package app.hdrtube.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.ui.PlayerView
import app.hdrtube.R
import app.hdrtube.decoder.DecoderConfig
import app.hdrtube.decoder.DecoderHelper
import app.hdrtube.decoder.HdrVideoRenderer
import app.hdrtube.net.Http
import app.hdrtube.player.Selection
import app.hdrtube.player.StreamSelector
import app.hdrtube.render.HdrVideoView
import app.hdrtube.util.CodecPreference
import app.hdrtube.util.Prefs
import app.hdrtube.yt.AdaptiveFormat
import app.hdrtube.yt.DashManifest
import app.hdrtube.yt.VideoDetails
import app.hdrtube.yt.YouTube
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.Locale

@UnstableApi
class PlayerActivity : ComponentActivity() {

  companion object {
    private const val EXTRA_ID = "id"
    fun intent(context: Context, videoId: String) =
      Intent(context, PlayerActivity::class.java).putExtra(EXTRA_ID, videoId)
  }

  private lateinit var prefs: Prefs
  private lateinit var playerView: PlayerView
  private lateinit var hdrView: HdrVideoView
  private lateinit var sdrView: SurfaceView
  private lateinit var stats: TextView
  private lateinit var message: TextView

  private var player: ExoPlayer? = null
  private var hdrRenderer: HdrVideoRenderer? = null
  private var details: VideoDetails? = null
  private var selection: Selection? = null
  private var droppedFrames = 0L
  private var droppedAtLastCheck = 0L
  private var renderedAtLastCheck = 0L
  /** Don't judge the window that contains start-up or a resolution switch: both drop frames briefly. */
  private var skipWatchdogWindow = true
  /** Consecutive 5 s windows with too many drops; two in a row means sustained. */
  private var badWindows = 0
  private var maxAllowedHeight = Int.MAX_VALUE
  private val ui = Handler(Looper.getMainLooper())

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    setContentView(R.layout.activity_player)
    prefs = Prefs(this)
    playerView = findViewById(R.id.player_view)
    // No controls over the video when it starts, pauses or ends; a remote key brings them up.
    playerView.controllerAutoShow = false
    playerView.controllerHideOnTouch = true
    playerView.hideController()
    hdrView = findViewById(R.id.hdr_view)
    sdrView = findViewById(R.id.sdr_view)
    stats = findViewById(R.id.stats)
    message = findViewById(R.id.message)
    stats.visibility = if (prefs.showStats) View.VISIBLE else View.GONE
    hdrView.outputPreference = prefs.output
    hdrView.displaySupportsHdr10 = displaySupportsHdr10()

    val id = intent.getStringExtra(EXTRA_ID)
      ?: intent.data?.toString()?.let { YouTube.parseVideoId(it) }
    if (id == null) {
      finish()
      return
    }
    load(id)
  }

  private fun displaySupportsHdr10(): Boolean {
    val d: Display = (if (Build.VERSION.SDK_INT >= 30) display else null)
      ?: @Suppress("DEPRECATION") windowManager.defaultDisplay
    @Suppress("DEPRECATION")
    val types = d.hdrCapabilities?.supportedHdrTypes ?: return false
    return types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10) ||
      types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS) ||
      types.contains(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION)
  }

  private fun load(videoId: String) {
    message.text = getString(R.string.loading)
    message.visibility = View.VISIBLE
    lifecycleScope.launch {
      try {
        val d = withContext(Dispatchers.IO) { YouTube.details(videoId) }
        details = d
        start(d)
      } catch (e: Exception) {
        showError("Could not load video: ${e.message ?: e.javaClass.simpleName}")
      }
    }
  }

  private fun start(d: VideoDetails) {
    val live = d.isLive && d.hlsManifestUrl != null
    val sel = if (live) null else StreamSelector.select(d, prefs.maxHeight, prefs.codec)
    if (!live && sel == null) {
      showError("No playable formats found for this video.")
      return
    }
    selection = sel
    val hdr = sel?.hdr == true
    message.visibility = View.GONE

    if (hdr) {
      // The buffer format must be chosen before the surface is created.
      hdrView.configureFor(wantHdr = true)
      hdrView.visibility = View.VISIBLE
      sdrView.visibility = View.GONE
      hdrView.contentFrameRate = sel!!.video.last().fps.toFloat()
      hdrView.setContentSize(sel.video.last().width, sel.video.last().height)
      if (Build.VERSION.SDK_INT >= 26) window.colorMode = ActivityInfo.COLOR_MODE_HDR
    } else {
      hdrView.visibility = View.GONE
      sdrView.visibility = View.VISIBLE
    }

    val threads = prefs.threads.takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors()
    val config = DecoderConfig(
      threads = threads,
      av1MaxFrameDelay = threads.coerceIn(1, 8),
      av1FilmGrain = prefs.filmGrain,
      helperPath = if (prefs.use64BitDecoder) DecoderHelper.pathIfUseful(this) else null,
    )
    val renderers = object : DefaultRenderersFactory(this) {
      override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
      ) {
        if (hdr) {
          out.add(HdrVideoRenderer(config, eventHandler, eventListener).also { hdrRenderer = it })
        } else {
          super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out,
          )
        }
      }
    }
    // Software decoding is bursty; a deeper buffer rides out network hiccups.
    val loadControl = DefaultLoadControl.Builder()
      .setBufferDurationsMs(30_000, 90_000, 2_000, 4_000)
      .build()
    val bandwidth = DefaultBandwidthMeter.Builder(this)
      .setInitialBitrateEstimate(40_000_000)
      .build()
    val p = ExoPlayer.Builder(this, renderers)
      .setLoadControl(loadControl)
      .setBandwidthMeter(bandwidth)
      .build()
    player = p
    playerView.player = p
    if (hdr) p.setVideoSurfaceView(hdrView) else p.setVideoSurfaceView(sdrView)

    p.addListener(object : Player.Listener {
      override fun onPlayerError(error: PlaybackException) {
        showError("Playback error: ${error.errorCodeName}\n${error.cause?.message ?: error.message}")
      }
    })
    p.addAnalyticsListener(object : AnalyticsListener {
      override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        this@PlayerActivity.droppedFrames += droppedFrames
      }
    })

    val dsf = OkHttpDataSource.Factory(Http.client)
    val source: MediaSource = if (live) {
      HlsMediaSource.Factory(dsf).createMediaSource(MediaItem.fromUri(d.hlsManifestUrl!!))
    } else {
      val mpd = DashManifest.build(sel!!.video, listOfNotNull(sel.audio), d.durationSec)
      val manifest = DashManifestParser().parse(Uri.parse("https://www.youtube.com/"), ByteArrayInputStream(mpd.toByteArray()))
      DashMediaSource.Factory(dsf).createMediaSource(
        manifest,
        MediaItem.Builder().setUri(Uri.parse("https://www.youtube.com/watch?v=${d.id}"))
          .setMimeType("application/dash+xml").build(),
      )
    }
    p.setMediaSource(source)
    p.prepare()
    p.playWhenReady = true
    if (sel != null) toast("${d.title}\n${sel.reason}")
    ui.post(statsTick)
    ui.postDelayed(watchdog, 8_000)
  }

  /** Steps the resolution down if the CPU cannot keep up (sustained frame drops). */
  private val watchdog = object : Runnable {
    override fun run() {
      val p = player ?: return
      val sel = selection
      val counters = p.videoDecoderCounters
      if (sel != null && sel.hdr && prefs.autoDowngrade && counters != null && p.isPlaying) {
        val rendered = counters.renderedOutputBufferCount.toLong()
        val dRendered = rendered - renderedAtLastCheck
        val dDropped = droppedFrames - droppedAtLastCheck
        val total = dRendered + dDropped
        if (skipWatchdogWindow) skipWatchdogWindow = false
        else if (total > 60 && dDropped * 100 / total > 12 && ++badWindows >= 2) {
          badWindows = 0
          // First try the other HDR codec at the same resolution (on a Shield TV's
          // Cortex-A57, VP9 decodes ~30% faster than AV1); only then drop resolution.
          // A codec switch restarts playback and schedules its own watchdog.
          if (switchCodec(sel)) return
          downgrade(sel.video)
        }
        if (total > 60 && dDropped * 100 / total <= 12) badWindows = 0
        renderedAtLastCheck = rendered
        droppedAtLastCheck = droppedFrames
      }
      ui.postDelayed(this, 5_000)
    }
  }

  private var codecSwitched = false

  /** Restarts playback with the other HDR codec; remembered as this device's preference. */
  private fun switchCodec(sel: Selection): Boolean {
    if (codecSwitched || prefs.codecAutoSwitched || maxAllowedHeight != Int.MAX_VALUE) return false
    val d = details ?: return false
    val p = player ?: return false
    val other = when (prefs.codec) {
      CodecPreference.AV1_FIRST -> CodecPreference.VP9_FIRST
      CodecPreference.VP9_FIRST -> CodecPreference.AV1_FIRST
      else -> return false
    }
    val alt = StreamSelector.select(d, prefs.maxHeight, other) ?: return false
    val current = p.videoFormat?.height ?: return false
    if (!alt.hdr || alt.video.last().codec == sel.video.last().codec || alt.video.last().height < current) return false
    codecSwitched = true
    prefs.codec = other
    prefs.codecAutoSwitched = true
    val position = p.currentPosition
    android.util.Log.w("HDRTube", "switching codec to ${alt.video.last().codec}: " + buildStats().replace('\n', '|'))
    ui.removeCallbacks(watchdog)
    ui.removeCallbacks(statsTick)
    p.release()
    player = null
    droppedFrames = 0; droppedAtLastCheck = 0; renderedAtLastCheck = 0; badWindows = 0
    skipWatchdogWindow = true
    start(d)
    player?.seekTo(position)
    toast("Switched to ${alt.video.last().codec}: it decodes faster on this device")
    return true
  }

  private fun downgrade(reps: List<AdaptiveFormat>) {
    val p = player ?: return
    val current = p.videoFormat?.height ?: return
    val lower = reps.filter { it.height < current }.maxByOrNull { it.height } ?: return
    maxAllowedHeight = lower.height
    skipWatchdogWindow = true
    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
      .setMaxVideoSize(Int.MAX_VALUE, lower.height)
      .build()
    toast("CPU can't keep up at ${current}p; dropping to ${lower.height}p")
    android.util.Log.w("HDRTube", "auto-downgrade ${current}p -> ${lower.height}p: " + buildStats().replace('\n', '|'))
  }

  private var statsLogTick = 0
  private val statsTick = object : Runnable {
    override fun run() {
      if (stats.visibility == View.VISIBLE) stats.text = buildStats()
      // Same stats in logcat every 5 s (tag HDRTube), for diagnosing over adb.
      if (++statsLogTick % 10 == 0 && player?.isPlaying == true) {
        android.util.Log.i("HDRTube", buildStats().replace('\n', '|') + "|" + (hdrRenderer?.takeWaitStats() ?: "") + "|" + hdrView.takeDrawStats())
      }
      ui.postDelayed(this, 500)
    }
  }

  @SuppressLint("DefaultLocale")
  private fun buildStats(): String {
    val p = player ?: return ""
    val f = p.videoFormat
    val c = p.videoDecoderCounters
    val s = hdrView.status
    val sb = StringBuilder()
    sb.append("Video: ").append(f?.let { "${it.width}x${it.height} ${it.codecs} ${it.frameRate.toInt()}fps ${it.bitrate / 1000}kbps" } ?: "-").append('\n')
    sb.append("Decoder: ").append(hdrRenderer?.decoderName ?: "hardware (MediaCodec)").append('\n')
    hdrRenderer?.helperError?.let { sb.append("64-bit process failed: ").append(it).append('\n') }
    if (c != null) {
      sb.append(String.format(Locale.US, "Rendered %d, dropped %d (max run %d), skipped %d\n",
        c.renderedOutputBufferCount, c.droppedBufferCount, c.maxConsecutiveDroppedBufferCount, c.skippedOutputBufferCount))
    }
    if (selection?.hdr == true) {
      sb.append("Output: ").append(s.surfaceFormat)
        .append(if (s.hdrSurface) "  [HDR10 signalled]" else "  [tone-mapped SDR]").append('\n')
      sb.append("Content transfer: ").append(s.transfer ?: "-")
      s.hdrInfo?.let { sb.append(String.format(Locale.US, "  mastering %.0f nits, MaxCLL %.0f", it.maxLuminance, it.maxCll)) }
      sb.append('\n')
      sb.append(String.format(Locale.US, "Upload %.1f ms, late frames replaced %d\n", s.lastUploadMs, s.droppedBeforeRender))
      sb.append("EGL PQ: ").append(s.eglPq).append(", SMPTE2086: ").append(s.eglMetadata)
        .append(", display HDR10: ").append(hdrView.displaySupportsHdr10).append('\n')
      s.error?.let { sb.append("Note: ").append(it).append('\n') }
    }
    sb.append(String.format(Locale.US, "Buffer %.1fs  Max height %s\n",
      (p.bufferedPosition - p.currentPosition) / 1000.0,
      if (maxAllowedHeight == Int.MAX_VALUE) "${prefs.maxHeight}p" else "${maxAllowedHeight}p (auto)"))
    sb.append(selection?.reason ?: "live (HLS)")
    return sb.toString()
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.action == KeyEvent.ACTION_DOWN) {
      when (event.keyCode) {
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_BUTTON_Y -> {
          val show = stats.visibility != View.VISIBLE
          // Only for this video: the overlay never stays on by accident.
          stats.visibility = if (show) View.VISIBLE else View.GONE
          return true
        }
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
          player?.let { it.playWhenReady = !it.playWhenReady }
          return true
        }
      }
    }
    // Any other key shows the controller, which handles seeking with the D-pad.
    if (playerView.dispatchKeyEvent(event)) return true
    return super.dispatchKeyEvent(event)
  }

  private fun showError(text: String) {
    message.text = text
    message.visibility = View.VISIBLE
  }

  private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

  override fun onStop() {
    super.onStop()
    player?.playWhenReady = false
  }

  override fun onDestroy() {
    super.onDestroy()
    ui.removeCallbacksAndMessages(null)
    player?.release()
    player = null
    if (::hdrView.isInitialized) hdrView.release()
  }
}
