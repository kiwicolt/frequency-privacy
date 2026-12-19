package app.hdrtube.render

import kotlin.math.roundToInt
import android.content.Context
import android.graphics.PixelFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.AttributeSet
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.video.VideoDecoderOutputBufferRenderer
import app.hdrtube.decoder.HdrFrame
import app.hdrtube.decoder.NativeDecoder
import app.hdrtube.decoder.HdrStaticInfo
import app.hdrtube.decoder.Transfer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * SurfaceView that displays [HdrFrame]s with OpenGL ES 3.
 *
 * In HDR mode the window surface is RGBA_1010102 with the EGL colour space
 * BT2020_PQ and SMPTE 2086 / CTA-861.3 metadata attached. SurfaceFlinger
 * passes that dataspace to the hardware composer, which is what switches the
 * HDMI output to HDR10 (the same signal a hardware decoder would give it).
 */
class HdrVideoView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
) : SurfaceView(context, attrs), VideoDecoderOutputBufferRenderer, SurfaceHolder.Callback {

  enum class OutputPreference { AUTO, HDR, SDR }

  /** What the view is actually doing, for the stats overlay. */
  data class Status(
    val hdrSurface: Boolean,
    val eglPq: Boolean,
    val eglMetadata: Boolean,
    val surfaceFormat: String,
    val renderedFrames: Long,
    val droppedBeforeRender: Long,
    val lastUploadMs: Float,
    val transfer: Transfer?,
    val hdrInfo: HdrStaticInfo?,
    val error: String?,
  )

  var outputPreference = OutputPreference.AUTO
  /**
   * Show PQ frames as a 10-bit RGB layer composed by the display hardware instead of
   * rendering them with the GPU (see hwpresent.cc). Set before [configureFor].
   */
  var preferDirect = false
  /** True while frames go straight to the display hardware. */
  @Volatile var directActive = false
    private set
  @Volatile private var direct = false
  private var presenter = 0L
  private var surfaceW = 0
  private var surfaceH = 0
  /** Set by the activity from Display.getHdrCapabilities(). */
  var displaySupportsHdr10 = true
  /** Content frame rate, used for Surface.setFrameRate (refresh-rate matching). */
  var contentFrameRate = 0f
    set(value) {
      field = value
      post { applyFrameRate() }
    }

  // URGENT_DISPLAY: presenting a frame on time must win over decoding the next ones.
  private val renderThread = HandlerThread("HdrTube:GL", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
  private val handler = Handler(renderThread.looper)
  private val pending = AtomicReference<VideoDecoderOutputBuffer?>(null)
  private var gl: GlState? = null
  private var surface: Surface? = null

  @Volatile var status = Status(false, false, false, "-", 0, 0, 0f, null, null, null)
    private set

  init {
    holder.addCallback(this)
  }

  /** Decides before the surface exists, because the buffer format has to be set up front. */
  fun configureFor(wantHdr: Boolean) {
    val useHdr = when (outputPreference) {
      OutputPreference.HDR -> true
      OutputPreference.SDR -> false
      OutputPreference.AUTO -> wantHdr && displaySupportsHdr10
    }
    holder.setFormat(if (useHdr) PixelFormat.RGBA_1010102 else PixelFormat.RGBA_8888)
    requestedHdr = useHdr
    val probe = if (preferDirect && useHdr && NativeDecoder.isAvailable) {
      runCatching { NativeDecoder.nHwProbe(1920, 1080) }.getOrDefault(0)
    } else 0
    direct = probe and 3 == 3
    if (preferDirect && useHdr) Log.i(TAG, "direct display path: probe=$probe, using=${direct}")
    if (preferDirect && useHdr && probe != 0) Log.i(TAG, "display buffers: " + NativeDecoder.nHwSurvey())
  }

  @Volatile private var requestedHdr = true

  private var contentW = 0
  private var contentH = 0

  /**
   * Renders into a buffer about the size of the video, not the screen, and
   * lets the display hardware upscale. On a 4K TV this cuts the GPU's
   * per-frame memory traffic ~4x (a 4K half-float frame is 66 MB), which the
   * CPU decoder shares on Tegra.
   */
  fun setContentSize(width: Int, height: Int) {
    contentW = width
    contentH = height
    post { applyBufferSize() }
  }

  private fun applyBufferSize() {
    val vw = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
    val vh = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
    // The direct path scales in the display hardware; keep the surface view-sized.
    if (direct) { holder.setSizeFromLayout(); return }
    if (contentW <= 0 || contentH <= 0 || vw <= 0 || vh <= 0) return
    // Largest scale-down that still holds the whole video at full resolution.
    val s = minOf(vw.toFloat() / contentW, vh.toFloat() / contentH)
    if (s <= 1.05f) { holder.setSizeFromLayout(); return }
    holder.setFixedSize((vw / s).roundToInt() and 1.inv(), (vh / s).roundToInt() and 1.inv())
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    applyBufferSize()
  }

  // VideoDecoderOutputBufferRenderer: called on the playback thread when a frame is due.
  override fun setOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
    val previous = pending.getAndSet(outputBuffer)
    if (previous != null) {
      previous.release()
      droppedBeforeRender++
    }
    handler.post(drawRunnable)
  }

  private var droppedBeforeRender = 0L
  private val drawRunnable = Runnable { drawPending() }

  override fun surfaceCreated(holder: SurfaceHolder) {
    val s = holder.surface
    surface = s
    applyFrameRate()
    surfaceW = holder.surfaceFrame.width()
    surfaceH = holder.surfaceFrame.height()
    handler.post {
      gl?.release()
      gl = null
      destroyPresenter()
      if (direct) {
        presenter = runCatching { NativeDecoder.nHwCreate(s) }.getOrDefault(0L)
        if (presenter != 0L) {
          if (contentFrameRate > 0f) NativeDecoder.nHwSetFrameRate(presenter, contentFrameRate)
          directActive = true
          updateDirectStatus(null)
          return@post
        }
        Log.w(TAG, "direct display path unavailable, using GL")
        direct = false
      }
      gl = GlState.create(s, requestedHdr).also { updateStatus(it, null) }
    }
  }

  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
    surfaceW = width
    surfaceH = height
    handler.post { gl?.setViewSize(width, height); gl?.redraw() }
  }

  /** Render thread only. */
  private fun destroyPresenter() {
    if (presenter != 0L) {
      NativeDecoder.nHwDestroy(presenter)
      presenter = 0L
    }
    directActive = false
  }

  /** Render thread only: switches to the GL path (unsupported frame, or the direct path failed). */
  private fun ensureGl(): GlState? {
    gl?.let { return it }
    if (presenter != 0L) NativeDecoder.nHwHide(presenter)
    directActive = false
    val s = surface ?: return null
    return GlState.create(s, requestedHdr).also { gl = it; updateStatus(it, null) }
  }

  private var directFrames = 0L
  private var directUploadMs = 0f
  private var directTransfer: Transfer? = null
  private var directInfo: HdrStaticInfo? = null
  private var directDropped = 0L
  private val mdArray = FloatArray(12)

  /** Render thread only. Returns false if the frame must go through GL instead. */
  private fun presentDirect(frame: HdrFrame): Boolean {
    val p = presenter
    if (p == 0L || frame.nativePicture == 0L || frame.transfer != Transfer.PQ) return false
    val info = frame.hdrInfo
    val md = info?.let {
      mdArray[0] = it.redX; mdArray[1] = it.redY; mdArray[2] = it.greenX; mdArray[3] = it.greenY
      mdArray[4] = it.blueX; mdArray[5] = it.blueY; mdArray[6] = it.whiteX; mdArray[7] = it.whiteY
      mdArray[8] = it.maxLuminance; mdArray[9] = it.minLuminance; mdArray[10] = it.maxCll; mdArray[11] = it.maxFall
      mdArray
    }
    val dataspace = if (frame.fullRange) DATASPACE_BT2020_PQ_FULL else DATASPACE_BT2020_PQ_LIMITED
    val t0 = System.nanoTime()
    val r = NativeDecoder.nHwPresent(p, frame.nativePicture, maxOf(1, surfaceW), maxOf(1, surfaceH), dataspace, md)
    if (r < 0) {
      Log.w(TAG, "direct display path failed ($r), switching to GL")
      direct = false
      destroyPresenter()
      return false
    }
    if (r == NativeDecoder.HW_DROPPED) directDropped++ else directFrames++
    directUploadMs = (System.nanoTime() - t0) / 1e6f
    directTransfer = frame.transfer
    directInfo = info
    if (directFrames == 1L) Log.i(TAG, "direct display path active: " + NativeDecoder.nHwInfo(p))
    if (directFrames % 300 == 0L) Log.i(TAG, NativeDecoder.nHwStats(p))
    return true
  }

  private fun updateDirectStatus(error: String?) {
    status = Status(
      hdrSurface = true,
      eglPq = true,
      eglMetadata = true,
      surfaceFormat = "RGBA_1010102 layer / BT2020_PQ (display hardware)",
      renderedFrames = directFrames,
      droppedBeforeRender = droppedBeforeRender + directDropped,
      lastUploadMs = directUploadMs,
      transfer = directTransfer,
      hdrInfo = directInfo,
      error = error,
    )
  }

  override fun surfaceDestroyed(holder: SurfaceHolder) {
    surface = null
    // EGL must let go of the surface before this callback returns.
    val done = java.util.concurrent.CountDownLatch(1)
    handler.post {
      gl?.release()
      gl = null
      destroyPresenter()
      done.countDown()
    }
    done.await(2, java.util.concurrent.TimeUnit.SECONDS)
  }

  fun release() {
    pending.getAndSet(null)?.release()
    handler.post {
      gl?.release()
      gl = null
      destroyPresenter()
      renderThread.quitSafely()
    }
  }

  private fun applyFrameRate() {
    val s = surface ?: return
    if (Build.VERSION.SDK_INT >= 30 && contentFrameRate > 0f && s.isValid) {
      val fps = contentFrameRate
      handler.post { if (presenter != 0L) NativeDecoder.nHwSetFrameRate(presenter, fps) }
      try {
        s.setFrameRate(contentFrameRate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
      } catch (t: Throwable) {
        Log.w(TAG, "setFrameRate failed", t)
      }
    }
  }

  @Volatile private var drawMsSum = 0f
  @Volatile private var drawMsMax = 0f
  @Volatile private var drawCount = 0

  /** Average / worst time per frame on the GL thread (upload + draw + swap) since the last call. */
  fun takeDrawStats(): String {
    val s = String.format(java.util.Locale.US, "draw avg %.1f ms, max %.1f ms (%d frames)",
      if (drawCount > 0) drawMsSum / drawCount else 0f, drawMsMax, drawCount)
    drawMsSum = 0f; drawMsMax = 0f; drawCount = 0
    return s
  }

  private fun drawPending() {
    val buffer = pending.getAndSet(null) ?: return
    if (presenter != 0L && buffer is HdrFrame) {
      try {
        val t0 = System.nanoTime()
        if (presentDirect(buffer)) {
          val ms = (System.nanoTime() - t0) / 1e6f
          drawMsSum += ms; drawCount++; if (ms > drawMsMax) drawMsMax = ms
          updateDirectStatus(null)
          buffer.release()
          return
        }
      } catch (t: Throwable) {
        Log.e(TAG, "direct present failed", t)
        direct = false
        destroyPresenter()
      }
    }
    val state = gl ?: ensureGl()
    if (state == null) {
      buffer.release()
      return
    }
    try {
      val t0 = System.nanoTime()
      state.draw(buffer)
      val ms = (System.nanoTime() - t0) / 1e6f
      drawMsSum += ms; drawCount++; if (ms > drawMsMax) drawMsMax = ms
      updateStatus(state, null)
    } catch (t: Throwable) {
      Log.e(TAG, "draw failed", t)
      updateStatus(state, t.message ?: t.toString())
    } finally {
      buffer.release()
    }
  }

  private fun updateStatus(state: GlState?, error: String?) {
    status = Status(
      hdrSurface = state?.hdr ?: false,
      eglPq = state?.hasPqExt ?: false,
      eglMetadata = state?.hasSmpte2086 ?: false,
      surfaceFormat = state?.formatName ?: "-",
      renderedFrames = state?.renderedFrames ?: 0,
      droppedBeforeRender = droppedBeforeRender,
      lastUploadMs = state?.lastUploadMs ?: 0f,
      transfer = state?.lastTransfer,
      hdrInfo = state?.currentHdrInfo,
      error = error ?: state?.initError,
    )
  }

  /** All EGL/GL state; only touched on the render thread. */
  private class GlState private constructor(
    val display: EGLDisplay,
    val context: EGLContext,
    val eglSurface: EGLSurface,
    val hdr: Boolean,
    val hasPqExt: Boolean,
    val hasSmpte2086: Boolean,
    val hasCta861: Boolean,
    val formatName: String,
    val initError: String?,
  ) {
    private val program: Int
    private val textures = IntArray(3)
    private val texSizes = Array(3) { IntArray(2) }
    private var viewW = 1
    private var viewH = 1
    private var frameW = 0
    private var frameH = 0
    private var haveFrame = false
    var renderedFrames = 0L
    var lastUploadMs = 0f
    var lastTransfer: Transfer? = null
    var currentHdrInfo: HdrStaticInfo? = null
    private var uniforms = IntArray(0)
    private var peakNits = 1000f
    private var lastFullRange = false
    private var lastBt2020 = true

    init {
      program = buildProgram()
      GLES30.glGenTextures(3, textures, 0)
      for (t in textures) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
      }
      GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
      val w = IntArray(1)
      val h = IntArray(1)
      EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, w, 0)
      EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, h, 0)
      setViewSize(w[0], h[0])
      clear()
    }

    fun setViewSize(w: Int, h: Int) {
      viewW = maxOf(1, w)
      viewH = maxOf(1, h)
    }

    private fun buildProgram(): Int {
      fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("shader: " + GLES30.glGetShaderInfoLog(s))
        return s
      }
      val p = GLES30.glCreateProgram()
      GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, Shaders.VERTEX))
      GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, Shaders.FRAGMENT))
      GLES30.glBindAttribLocation(p, 0, "aPos")
      GLES30.glBindAttribLocation(p, 1, "aTex")
      GLES30.glLinkProgram(p)
      val ok = IntArray(1)
      GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
      if (ok[0] == 0) throw IllegalStateException("link: " + GLES30.glGetProgramInfoLog(p))
      GLES30.glUseProgram(p)
      GLES30.glUniform1i(GLES30.glGetUniformLocation(p, "uY"), 0)
      GLES30.glUniform1i(GLES30.glGetUniformLocation(p, "uU"), 1)
      GLES30.glUniform1i(GLES30.glGetUniformLocation(p, "uV"), 2)
      uniforms = intArrayOf(
        GLES30.glGetUniformLocation(p, "uLumaSize"),
        GLES30.glGetUniformLocation(p, "uChromaSize"),
        GLES30.glGetUniformLocation(p, "uTransfer"),
        GLES30.glGetUniformLocation(p, "uHdrOutput"),
        GLES30.glGetUniformLocation(p, "uFullRange"),
        GLES30.glGetUniformLocation(p, "uBt2020"),
        GLES30.glGetUniformLocation(p, "uPeakNits"),
      )
      return p
    }

    private fun clear() {
      GLES30.glViewport(0, 0, viewW, viewH)
      GLES30.glClearColor(0f, 0f, 0f, 1f)
      GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
      EGL14.eglSwapBuffers(display, eglSurface)
    }

    fun redraw() {
      if (haveFrame) drawQuad() else clear()
    }

    /** Binds texture [i] on unit i, (re)allocating it as R16UI w x h if the size changed. */
    private fun ensureTexture(i: Int, w: Int, h: Int) {
      GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + i)
      GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[i])
      if (texSizes[i][0] != w || texSizes[i][1] != h) {
        GLES30.glTexImage2D(
          GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI, w, h, 0,
          GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, null,
        )
        texSizes[i][0] = w
        texSizes[i][1] = h
      }
    }

    fun draw(buffer: VideoDecoderOutputBuffer) {
      val t0 = System.nanoTime()
      frameW = buffer.width
      frameH = buffer.height
      val heights = intArrayOf(frameH, (frameH + 1) / 2, (frameH + 1) / 2)
      val handle = (buffer as? HdrFrame)?.nativePicture ?: 0L
      if (handle != 0L) {
        // Zero-copy: upload straight from the decoder's picture memory.
        val widths = intArrayOf(frameW, (frameW + 1) / 2, (frameW + 1) / 2)
        for (i in 0..2) ensureTexture(i, widths[i], heights[i])
        NativeDecoder.nUploadHeld(handle, textures[0], textures[1], textures[2])
      } else {
        val planes = buffer.yuvPlanes ?: return
        val strides = buffer.yuvStrides ?: return
        for (i in 0..2) {
          ensureTexture(i, strides[i] / 2, heights[i])
          planes[i].position(0)
          GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, 0, strides[i] / 2, heights[i],
            GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, planes[i],
          )
        }
      }
      lastUploadMs = (System.nanoTime() - t0) / 1e6f
      val frame = buffer as? HdrFrame
      val transfer = frame?.transfer ?: Transfer.SDR
      lastTransfer = transfer
      lastFullRange = frame?.fullRange ?: false
      lastBt2020 = frame?.bt2020 ?: false
      val info = frame?.hdrInfo
      if (info != currentHdrInfo) {
        currentHdrInfo = info
        peakNits = info?.let { if (it.maxCll > 0) it.maxCll else it.maxLuminance } ?: 1000f
        if (hdr && info != null) applyMetadata(info)
      }
      haveFrame = true
      drawQuad()
      renderedFrames++
    }

    private fun drawQuad() {
      // Letterbox to the frame's aspect ratio.
      val frameAspect = frameW.toFloat() / maxOf(1, frameH)
      val viewAspect = viewW.toFloat() / viewH
      var sx = 1f
      var sy = 1f
      if (frameAspect > viewAspect) sy = viewAspect / frameAspect else sx = frameAspect / viewAspect
      GLES30.glViewport(0, 0, viewW, viewH)
      GLES30.glClearColor(0f, 0f, 0f, 1f)
      GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
      GLES30.glUseProgram(program)
      GLES30.glUniform2f(uniforms[0], frameW.toFloat(), frameH.toFloat())
      GLES30.glUniform2f(uniforms[1], ((frameW + 1) / 2).toFloat(), ((frameH + 1) / 2).toFloat())
      GLES30.glUniform1i(uniforms[2], when (lastTransfer) { Transfer.PQ -> 1; Transfer.HLG -> 2; else -> 0 })
      GLES30.glUniform1i(uniforms[3], if (hdr) 1 else 0)
      GLES30.glUniform1i(uniforms[4], if (lastFullRange) 1 else 0)
      GLES30.glUniform1i(uniforms[5], if (lastBt2020) 1 else 0)
      GLES30.glUniform1f(uniforms[6], peakNits)
      val verts = floatArrayOf(
        -sx, -sy, 0f, 1f,
        sx, -sy, 1f, 1f,
        -sx, sy, 0f, 0f,
        sx, sy, 1f, 0f,
      )
      val vb = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
      vb.put(verts).position(0)
      GLES30.glEnableVertexAttribArray(0)
      GLES30.glEnableVertexAttribArray(1)
      vb.position(0)
      GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vb)
      vb.position(2)
      GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vb)
      GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
      EGL14.eglSwapBuffers(display, eglSurface)
    }

    private fun applyMetadata(i: HdrStaticInfo) {
      val s = EGL_METADATA_SCALING_EXT.toFloat()
      fun set(attr: Int, v: Float) {
        EGL14.eglSurfaceAttrib(display, eglSurface, attr, (v * s).toInt())
      }
      if (hasSmpte2086) {
        set(EGL_SMPTE2086_DISPLAY_PRIMARY_RX_EXT, i.redX)
        set(EGL_SMPTE2086_DISPLAY_PRIMARY_RY_EXT, i.redY)
        set(EGL_SMPTE2086_DISPLAY_PRIMARY_GX_EXT, i.greenX)
        set(EGL_SMPTE2086_DISPLAY_PRIMARY_GY_EXT, i.greenY)
        set(EGL_SMPTE2086_DISPLAY_PRIMARY_BX_EXT, i.blueX)
        set(EGL_SMPTE2086_DISPLAY_PRIMARY_BY_EXT, i.blueY)
        set(EGL_SMPTE2086_WHITE_POINT_X_EXT, i.whiteX)
        set(EGL_SMPTE2086_WHITE_POINT_Y_EXT, i.whiteY)
        set(EGL_SMPTE2086_MAX_LUMINANCE_EXT, i.maxLuminance)
        set(EGL_SMPTE2086_MIN_LUMINANCE_EXT, i.minLuminance)
      }
      if (hasCta861 && i.maxCll > 0) {
        set(EGL_CTA861_3_MAX_CONTENT_LIGHT_LEVEL_EXT, i.maxCll)
        set(EGL_CTA861_3_MAX_FRAME_AVERAGE_LEVEL_EXT, i.maxFall)
      }
    }

    fun release() {
      EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
      EGL14.eglDestroySurface(display, eglSurface)
      EGL14.eglDestroyContext(display, context)
    }

    companion object {
      fun create(surface: Surface, wantHdr: Boolean): GlState? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return null
        val ext = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS) ?: ""
        val hasPq = ext.contains("EGL_EXT_gl_colorspace_bt2020_pq")
        val hasColorspace = ext.contains("EGL_KHR_gl_colorspace")
        val hasSmpte = ext.contains("EGL_EXT_surface_SMPTE2086_metadata")
        val hasCta = ext.contains("EGL_EXT_surface_CTA861_3_metadata")

        var error: String? = null
        if (wantHdr && !(hasPq && hasColorspace)) {
          error = "EGL driver lacks EGL_EXT_gl_colorspace_bt2020_pq; tone-mapping to SDR"
        }
        val hdr = wantHdr && hasPq && hasColorspace
        val config = chooseConfig(display, hdr)
          ?: if (hdr) {
            return create(surface, false)?.let {
              GlState(it.display, it.context, it.eglSurface, false, hasPq, hasSmpte, hasCta, it.formatName,
                "No 10-bit EGL config; tone-mapping to SDR")
            }
          } else return null
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        val surfAttribs = if (hdr) {
          intArrayOf(EGL_GL_COLORSPACE_KHR, EGL_GL_COLORSPACE_BT2020_PQ_EXT, EGL14.EGL_NONE)
        } else {
          intArrayOf(EGL14.EGL_NONE)
        }
        val eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, surfAttribs, 0)
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
          EGL14.eglDestroyContext(display, context)
          if (hdr) {
            Log.w(TAG, "HDR window surface failed (0x${Integer.toHexString(EGL14.eglGetError())}), falling back")
            return create(surface, false)?.let {
              GlState(it.display, it.context, it.eglSurface, false, hasPq, hasSmpte, hasCta, it.formatName,
                "BT2020_PQ window surface rejected by driver; tone-mapping to SDR")
            }
          }
          return null
        }
        EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        EGL14.eglSwapInterval(display, 1)
        return GlState(
          display, context, eglSurface, hdr, hasPq, hasSmpte, hasCta,
          if (hdr) "$lastConfigFormat / BT2020_PQ" else "RGBA_8888 / sRGB",
          error,
        )
      }

      private fun chooseConfig(display: EGLDisplay, hdr: Boolean): EGLConfig? {
        val bits = if (hdr) intArrayOf(10, 10, 10, 2) else intArrayOf(8, 8, 8, 8)
        val attribs = intArrayOf(
          EGL14.EGL_RED_SIZE, bits[0],
          EGL14.EGL_GREEN_SIZE, bits[1],
          EGL14.EGL_BLUE_SIZE, bits[2],
          EGL14.EGL_ALPHA_SIZE, bits[3],
          EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
          EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
          EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(16)
        val n = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, configs.size, n, 0)) return null
        // eglChooseConfig sorts deeper configs first; insist on the exact depth.
        for (i in 0 until n[0]) {
          val c = configs[i] ?: continue
          val v = IntArray(1)
          EGL14.eglGetConfigAttrib(display, c, EGL14.EGL_RED_SIZE, v, 0)
          val r = v[0]
          EGL14.eglGetConfigAttrib(display, c, EGL14.EGL_ALPHA_SIZE, v, 0)
          if (r == bits[0] && v[0] == bits[3]) { if (hdr) lastConfigFormat = "RGBA_1010102"; return c }
        }
        if (!hdr) return null
        // Some drivers (Tegra) don't match the exact request: take any 10-bit
        // window config, and log what exists so a failure is diagnosable.
        val all = arrayOfNulls<EGLConfig>(256)
        val count = IntArray(1)
        if (!EGL14.eglGetConfigs(display, all, 0, all.size, count, 0)) return null
        fun attr(c: EGLConfig, a: Int): Int { val v = IntArray(1); EGL14.eglGetConfigAttrib(display, c, a, v, 0); return v[0] }
        val seen = LinkedHashSet<String>()
        var best: EGLConfig? = null
        for (i in 0 until count[0]) {
          val c = all[i] ?: continue
          val r = attr(c, EGL14.EGL_RED_SIZE); val g = attr(c, EGL14.EGL_GREEN_SIZE)
          val b = attr(c, EGL14.EGL_BLUE_SIZE); val a = attr(c, EGL14.EGL_ALPHA_SIZE)
          val window = attr(c, EGL14.EGL_SURFACE_TYPE) and EGL14.EGL_WINDOW_BIT != 0
          val es3 = attr(c, EGL14.EGL_RENDERABLE_TYPE) and EGL_OPENGL_ES3_BIT != 0
          seen += "R${r}G${g}B${b}A${a}${if (window) "w" else ""}${if (es3) "3" else ""}"
          if (best == null && r == 10 && g == 10 && b == 10 && window && es3) best = c
        }
        if (best != null) { lastConfigFormat = "RGBA_1010102"; return best }
        // No 10-bit surface (Tegra X1): a half-float surface carries PQ just as well.
        val ext = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS) ?: ""
        var f16: EGLConfig? = null
        if (ext.contains("EGL_EXT_pixel_format_float")) {
          val fAttribs = intArrayOf(
            EGL_COLOR_COMPONENT_TYPE_EXT, EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT,
            EGL14.EGL_RED_SIZE, 16, EGL14.EGL_GREEN_SIZE, 16, EGL14.EGL_BLUE_SIZE, 16, EGL14.EGL_ALPHA_SIZE, 16,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
          )
          val fc = arrayOfNulls<EGLConfig>(4)
          val fn = IntArray(1)
          if (EGL14.eglChooseConfig(display, fAttribs, 0, fc, 0, fc.size, fn, 0) && fn[0] > 0) f16 = fc[0]
        }
        Log.i(TAG, "EGL configs: ${seen.joinToString()}; 10-bit: none; FP16: ${if (f16 != null) "yes" else "no"}")
        if (f16 != null) lastConfigFormat = "RGBA_F16"
        return f16
      }
    }
  }

  companion object {
    private const val TAG = "HdrVideoView"
    // ADATASPACE: STANDARD_BT2020 | TRANSFER_ST2084 | RANGE_LIMITED / RANGE_FULL.
    private const val DATASPACE_BT2020_PQ_LIMITED = 298188800
    private const val DATASPACE_BT2020_PQ_FULL = 163971072
    private const val EGL_OPENGL_ES3_BIT = 0x40
    private const val EGL_COLOR_COMPONENT_TYPE_EXT = 0x3339
    private const val EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT = 0x333B
    /** Pixel format of the last HDR config chosen, for the stats overlay. */
    @Volatile private var lastConfigFormat = "RGBA_1010102"
    private const val EGL_GL_COLORSPACE_KHR = 0x309D
    private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
    private const val EGL_SMPTE2086_DISPLAY_PRIMARY_RX_EXT = 0x3341
    private const val EGL_SMPTE2086_DISPLAY_PRIMARY_RY_EXT = 0x3342
    private const val EGL_SMPTE2086_DISPLAY_PRIMARY_GX_EXT = 0x3343
    private const val EGL_SMPTE2086_DISPLAY_PRIMARY_GY_EXT = 0x3344
    private const val EGL_SMPTE2086_DISPLAY_PRIMARY_BX_EXT = 0x3345
    private const val EGL_SMPTE2086_DISPLAY_PRIMARY_BY_EXT = 0x3346
    private const val EGL_SMPTE2086_WHITE_POINT_X_EXT = 0x3347
    private const val EGL_SMPTE2086_WHITE_POINT_Y_EXT = 0x3348
    private const val EGL_SMPTE2086_MAX_LUMINANCE_EXT = 0x3349
    private const val EGL_SMPTE2086_MIN_LUMINANCE_EXT = 0x334A
    private const val EGL_METADATA_SCALING_EXT = 50000
    private const val EGL_CTA861_3_MAX_CONTENT_LIGHT_LEVEL_EXT = 0x3360
    private const val EGL_CTA861_3_MAX_FRAME_AVERAGE_LEVEL_EXT = 0x3361
  }
}
