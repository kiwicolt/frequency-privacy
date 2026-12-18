package app.hdrtube.ui

import android.graphics.Color
import android.opengl.EGL14
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Display
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.hdrtube.R
import app.hdrtube.decoder.Benchmark
import app.hdrtube.decoder.DecoderHelper
import app.hdrtube.util.Prefs
import app.hdrtube.decoder.NativeDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows what the device can do for HDR, and benchmarks the software decoders. */
class DiagnosticsActivity : ComponentActivity() {
  private lateinit var out: TextView
  private lateinit var apply: Button
  private var last: Benchmark.Result? = null

  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), dp(32), dp(48), dp(32)) }
    val bench = Button(this).apply {
      text = "Run decoder benchmark (1080p60 HDR, ~30 s)"
      isAllCaps = false
      setTextColor(Color.WHITE)
      background = getDrawable(R.drawable.button_bg)
      setPadding(dp(24), 0, dp(24), 0)
      setOnClickListener { runBenchmark() }
    }
    col.addView(bench)
    apply = Button(this).apply {
      text = "Apply recommended settings"
      isAllCaps = false
      setTextColor(Color.WHITE)
      background = getDrawable(R.drawable.button_bg)
      setPadding(dp(24), 0, dp(24), 0)
      visibility = android.view.View.GONE
      setOnClickListener { applyRecommended() }
    }
    col.addView(apply)
    out = TextView(this).apply {
      setTextColor(Color.WHITE)
      typeface = android.graphics.Typeface.MONOSPACE
      textSize = 14f
      setPadding(0, dp(16), 0, 0)
    }
    col.addView(out)
    setContentView(ScrollView(this).apply { addView(col) })
    bench.requestFocus()
    out.text = deviceInfo()
  }

  private fun deviceInfo(): String {
    val sb = StringBuilder()
    sb.append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}\n")
    sb.append("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}  CPU cores: ${Runtime.getRuntime().availableProcessors()}\n")
    sb.append("64-bit decoder process: ${DecoderHelper.unavailableReason(this) ?: "available"}\n")
    sb.append("Native decoders: ")
    if (NativeDecoder.isAvailable) {
      sb.append("dav1d ${NativeDecoder.nVersion(NativeDecoder.CODEC_AV1)}, FFmpeg ${NativeDecoder.nVersion(NativeDecoder.CODEC_VP9)}\n")
    } else sb.append("NOT LOADED\n")

    @Suppress("DEPRECATION")
    val d: Display = (if (Build.VERSION.SDK_INT >= 30) display else null) ?: windowManager.defaultDisplay
    @Suppress("DEPRECATION")
    val caps = d.hdrCapabilities
    val types = caps?.supportedHdrTypes?.map {
      when (it) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
        else -> "type $it"
      }
    } ?: emptyList()
    sb.append("Display HDR types: ${if (types.isEmpty()) "none reported" else types.joinToString()}\n")
    if (caps != null) sb.append("Display luminance: max ${caps.desiredMaxLuminance} / avg ${caps.desiredMaxAverageLuminance} / min ${caps.desiredMinLuminance}\n")
    if (Build.VERSION.SDK_INT >= 26) sb.append("Wide colour gamut: ${d.isWideColorGamut}\n")
    sb.append("Current mode: ${d.mode.physicalWidth}x${d.mode.physicalHeight} @ ${d.mode.refreshRate} Hz\n")
    sb.append("Modes: ${d.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${"%.2f".format(it.refreshRate)}" }}\n")

    val eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    val v = IntArray(2)
    EGL14.eglInitialize(eglDisplay, v, 0, v, 1)
    val ext = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS) ?: ""
    fun has(name: String) = "  ${if (ext.contains(name)) "yes" else "NO "}  $name\n"
    sb.append("EGL ${v[0]}.${v[1]} ${EGL14.eglQueryString(eglDisplay, EGL14.EGL_VENDOR)}\n")
    sb.append(has("EGL_KHR_gl_colorspace"))
    sb.append(has("EGL_EXT_gl_colorspace_bt2020_pq"))
    sb.append(has("EGL_EXT_surface_SMPTE2086_metadata"))
    sb.append(has("EGL_EXT_surface_CTA861_3_metadata"))
    sb.append(has("EGL_EXT_pixel_format_float"))
    sb.append("\nHDR output needs: a display HDR type above (or 'Always HDR10' in Settings),\n")
    sb.append("EGL_EXT_gl_colorspace_bt2020_pq, and the Shield's 'Match content dynamic range'\n")
    sb.append("setting enabled (Settings > Device Preferences > Display & Sound > Advanced).\n")
    return sb.toString()
  }

  private fun runBenchmark() {
    val info = deviceInfo()
    out.text = info + "\nBenchmarking… (decoding as fast as possible)\n"
    apply.visibility = android.view.View.GONE
    lifecycleScope.launch {
      val r = withContext(Dispatchers.Default) {
        Benchmark.run(this@DiagnosticsActivity) { msg -> runOnUiThread { out.text = info + "\n" + msg + "\n" } }
      }
      last = r
      val rec = if (r.best == null) "" else
        "\nRecommended: codec '${r.recommendedCodec.label}', 64-bit process ${if (r.recommendedHelper) "on" else "off"}, " +
          "max resolution ${r.recommendedMaxHeight}p\n"
      out.text = info + "\n" + r.report + rec
      if (r.best != null) apply.visibility = android.view.View.VISIBLE
    }
  }

  private fun applyRecommended() {
    val r = last ?: return
    val prefs = Prefs(this)
    prefs.codec = r.recommendedCodec
    prefs.use64BitDecoder = r.recommendedHelper
    prefs.maxHeight = r.recommendedMaxHeight
    android.widget.Toast.makeText(this, "Settings updated", android.widget.Toast.LENGTH_SHORT).show()
  }
}
