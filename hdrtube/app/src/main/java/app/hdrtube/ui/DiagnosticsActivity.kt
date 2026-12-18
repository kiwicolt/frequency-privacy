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
import app.hdrtube.decoder.NativeDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows what the device can do for HDR, and benchmarks the software decoders. */
class DiagnosticsActivity : ComponentActivity() {
  private lateinit var out: TextView

  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), dp(32), dp(48), dp(32)) }
    val bench = Button(this).apply {
      text = "Run decoder benchmark (1080p 10-bit, ~30 s)"
      isAllCaps = false
      setTextColor(Color.WHITE)
      background = getDrawable(R.drawable.button_bg)
      setPadding(dp(24), 0, dp(24), 0)
      setOnClickListener { runBenchmark() }
    }
    col.addView(bench)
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
    out.text = deviceInfo() + "\nBenchmarking… (decoding as fast as possible)\n"
    lifecycleScope.launch {
      val results = withContext(Dispatchers.Default) { Benchmark.runAll(this@DiagnosticsActivity) }
      out.text = deviceInfo() + "\n" + results
    }
  }
}
