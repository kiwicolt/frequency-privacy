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
    // "direct" extra (adb testing) overrides the setting.
    hdrView.preferDirect = if (intent.hasExtra("direct")) intent.getBooleanExtra("direct", false) else prefs.directDisplay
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
    val sel = if (live) null else StreamSelector.select(d, prefs.maxHeight, prefs.effectiveCodec)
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
      vp9Threads = (2 * threads).coerceIn(4, 8),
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
    // Keep 45 s buffered and top it up continuously (min == max). With a gap
    // between the two, the player downloads a minute of video in one burst,
    // and that burst competes with the software decoder for the CPU: on a
    // Shield TV, a refill during a heavy scene was enough to drop frames.
    val loadControl = DefaultLoadControl.Builder()
      .setBufferDurationsMs(45_000, 45_000, 2_000, 4_000)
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
    ui.post(statsTick)
    ui.postDelayed(watchdog, 8_000)
    if (hdr) ui.post(pacer)
  }

  // Elastic pacing. In a heavy scene the software decoder can run a few per
  // cent under real time. Dropping frames doesn't help (each one is decoded
  // anyway) and changing resolution causes a visible hitch, so instead the
  // playback clock slows by 3-9% (audio is time-stretched, pitch unchanged)
  // until the decoder is ahead again. Every frame is shown, at full resolution.
  private var paceLevel = 0
  private var paceChangedAt = 0L
  private var paceMinSince = 0L

  private val pacer = object : Runnable {
    override fun run() {
      val p = player
      val r = hdrRenderer
      if (p != null && r != null && p.isPlaying) {
        val lagMs = -r.lastEarlyUs / 1000
        val ahead = r.queuedAhead
        val now = android.os.SystemClock.elapsedRealtime()
        val target = when {
          lagMs > 15 || ahead <= 1 -> minOf(paceLevel + 1, PACES.lastIndex)
          ahead >= 8 && lagMs < 0 -> maxOf(paceLevel - 1, 0)
          else -> paceLevel
        }
        // React quickly when falling behind, return to normal speed slowly.
        val dwell = if (target > paceLevel) 1_000L else 3_000L
        if (target != paceLevel && now - paceChangedAt >= dwell) {
          paceLevel = target
          paceChangedAt = now
          p.setPlaybackSpeed(PACES[paceLevel])
          android.util.Log.i("HDRTube", "pace ${(PACES[paceLevel] * 100).toInt()}% (lag ${lagMs}ms, ahead $ahead)")
        }
        paceMinSince = if (paceLevel == PACES.lastIndex) (if (paceMinSince == 0L) now else paceMinSince) else 0L
      }
      ui.postDelayed(this, 250)
    }
  }

  private fun resetPace() {
    paceLevel = 0
    paceChangedAt = android.os.SystemClock.elapsedRealtime()
    paceMinSince = 0L
    player?.setPlaybackSpeed(1f)
  }

  /** Steps the resolution down if the CPU cannot keep up (sustained frame drops). */
  // Adaptive resolution driven by the CPU, not the network: step down when
  // frames drop, step back up when the CPU has room again. Each failed step
  // up doubles the wait before the next try, so a heavy video settles.
  private var lastCpuMs = 0L
  private var lastWallMs = 0L
  private var calmWindows = 0
  private var lastDowngradeAt = 0L
  private var lastUpgradeAt = 0L
  private var upgradeBackoffMs = 20_000L

  private val watchdog = object : Runnable {
    override fun run() {
      val p = player ?: return
      val sel = selection
      val counters = p.videoDecoderCounters
      val cpuMs = android.os.Process.getElapsedCpuTime()
      val wallMs = android.os.SystemClock.elapsedRealtime()
      val cpuFrac = if (lastWallMs > 0) (cpuMs - lastCpuMs).toDouble() /
        ((wallMs - lastWallMs) * Runtime.getRuntime().availableProcessors()) else 1.0
      lastCpuMs = cpuMs
      lastWallMs = wallMs
      if (sel != null && sel.hdr && prefs.autoDowngrade && counters != null && p.isPlaying) {
        val rendered = counters.renderedOutputBufferCount.toLong()
        val dRendered = rendered - renderedAtLastCheck
        val dDropped = droppedFrames - droppedAtLastCheck
        val total = dRendered + dDropped
        val dropPct = if (total > 0) dDropped * 100 / total else 0
        renderedAtLastCheck = rendered
        droppedAtLastCheck = droppedFrames
        android.util.Log.i("HDRTube", String.format(Locale.US, "window: %d rendered, %d dropped, cpu %.0f%%, pace %d%%, %dp",
          dRendered, dDropped, cpuFrac * 100, (PACES[paceLevel] * 100).toInt(), p.videoFormat?.height ?: 0))
        if (skipWatchdogWindow) {
          skipWatchdogWindow = false
        } else if (total > 60 && (dropPct > 25 || (dropPct > 12 && ++badWindows >= 2))) {
          badWindows = 0
          calmWindows = 0
          downgrade(sel.video)
        } else if (paceMinSince > 0 && wallMs - paceMinSince > 45_000) {
          // Slowed to the limit for 45 s: this size is too heavy for this video.
          calmWindows = 0
          downgrade(sel.video)
        } else {
          if (dropPct <= 12) badWindows = 0
          calmWindows = if (dropPct <= 2 && total > 60 && paceLevel == 0) calmWindows + 1 else 0
          maybeUpgrade(sel.video, cpuFrac)
        }
      }
      ui.postDelayed(this, 5_000)
    }
  }

  private fun maybeUpgrade(reps: List<AdaptiveFormat>, cpuFrac: Double) {
    val p = player ?: return
    if (maxAllowedHeight == Int.MAX_VALUE || calmWindows < 4) return
    val now = android.os.SystemClock.elapsedRealtime()
    if (now - lastDowngradeAt < upgradeBackoffMs) return
    val current = reps.filter { it.height <= maxAllowedHeight }.maxByOrNull { it.height } ?: return
    val next = reps.filter { it.height > current.height }.minByOrNull { it.height } ?: return
    // Predict the load at the next size: overhead (~10% of the CPU) stays,
    // decoding scales with pixels.
    val ratio = (next.width.toDouble() * next.height) / (current.width.toDouble() * current.height)
    val predicted = 0.10 + ratio * (cpuFrac - 0.10).coerceAtLeast(0.0)
    if (predicted > 0.70) return
    val top = reps.maxOf { it.height }
    maxAllowedHeight = if (next.height >= top) Int.MAX_VALUE else next.height
    lastUpgradeAt = now
    calmWindows = 0
    skipWatchdogWindow = true
    resetPace()
    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
      .setMaxVideoSize(Int.MAX_VALUE, if (maxAllowedHeight == Int.MAX_VALUE) prefs.maxHeight else next.height)
      .build()
    android.util.Log.i("HDRTube", String.format(java.util.Locale.US,
      "auto-upgrade %dp -> %dp (CPU %.0f%%, predicted %.0f%%)", current.height, next.height, cpuFrac * 100, predicted * 100))
  }

  private fun downgrade(reps: List<AdaptiveFormat>) {
    val p = player ?: return
    val current = p.videoFormat?.height ?: return
    val lower = reps.filter { it.height < current }.maxByOrNull { it.height } ?: return
    val now = android.os.SystemClock.elapsedRealtime()
    // Dropping again soon after stepping up: that size is too heavy here; wait longer next time.
    upgradeBackoffMs = if (lastUpgradeAt > 0 && now - lastUpgradeAt < 60_000) minOf(upgradeBackoffMs * 2, 600_000L) else 20_000L
    lastDowngradeAt = now
    maxAllowedHeight = lower.height
    skipWatchdogWindow = true
    resetPace()
    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
      .setMaxVideoSize(Int.MAX_VALUE, lower.height)
      .build()
    android.util.Log.w("HDRTube", "auto-downgrade ${current}p -> ${lower.height}p (retry in ${upgradeBackoffMs / 1000}s): " + buildStats().replace('\n', '|'))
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
    if (hdrRenderer != null) {
      sb.append(String.format(Locale.US, "Pace %d%%, decoder ahead %d frames\n",
        (PACES[paceLevel] * 100).toInt(), hdrRenderer?.queuedAhead ?: 0))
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

private val PACES = floatArrayOf(1f, 0.97f, 0.94f, 0.91f)
