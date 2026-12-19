package app.hdrtube.ui

import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import app.hdrtube.R
import app.hdrtube.render.HdrVideoView
import app.hdrtube.util.CodecPreference
import app.hdrtube.util.Prefs

/** Each row is a button that cycles through its values. */
class SettingsActivity : ComponentActivity() {
  private lateinit var prefs: Prefs
  private lateinit var list: LinearLayout

  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    prefs = Prefs(this)
    list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), dp(32), dp(48), dp(32)) }
    setContentView(ScrollView(this).apply { addView(list) })
    render()
  }

  private fun render() {
    list.removeAllViews()
    list.addView(TextView(this).apply { text = "Settings"; textSize = 26f; setTextColor(Color.WHITE) })
    val cores = Runtime.getRuntime().availableProcessors()
    row("Maximum HDR resolution", "${prefs.maxHeight}p",
      "1080p is the realistic ceiling for software decoding on a Shield. Higher settings will usually stutter; the player steps down automatically if it cannot keep up.") {
      val opts = listOf(720, 1080, 1440, 2160)
      prefs.maxHeight = opts[(opts.indexOf(prefs.maxHeight) + 1) % opts.size]
    }
    row("Codec",
      if (prefs.codec == CodecPreference.AUTO)
        "Automatic: ${if (prefs.effectiveCodec == CodecPreference.VP9_FIRST) "VP9" else "AV1"} on this device"
      else prefs.codec.label,
      "Which is faster depends on the CPU: on a Shield TV (Cortex-A57) VP9 decodes ~30% faster; on newer chips AV1 does.") {
      val v = CodecPreference.values()
      prefs.codec = v[(prefs.codec.ordinal + 1) % v.size]
    }
    row("Video output", when (prefs.output) {
      HdrVideoView.OutputPreference.AUTO -> "Auto (HDR10 if the TV supports it)"
      HdrVideoView.OutputPreference.HDR -> "Always HDR10"
      HdrVideoView.OutputPreference.SDR -> "Always tone-map to SDR"
    }, "Force HDR10 if your TV supports HDR but the Shield does not report it.") {
      val v = HdrVideoView.OutputPreference.values()
      prefs.output = v[(prefs.output.ordinal + 1) % v.size]
    }
    row("HDR output buffers", if (prefs.directDisplay) "10-bit (default)" else "Half-float",
      "10-bit renders each frame into 10-bit buffers handed straight to the display, half the memory traffic of a half-float EGL surface, which leaves more for the decoder. Falls back to half-float automatically if the device can't.") {
      prefs.directDisplay = !prefs.directDisplay
    }
    row("Decoder threads", if (prefs.threads == 0) "Auto ($cores)" else "${prefs.threads}", "") {
      prefs.threads = (prefs.threads + 1) % (cores + 3)
    }
    row("AV1 film grain", if (prefs.filmGrain) "On" else "Off (faster)", "Turning grain synthesis off saves CPU on AV1 streams that use it.") {
      prefs.filmGrain = !prefs.filmGrain
    }
    row("Auto-lower resolution on frame drops", if (prefs.autoDowngrade) "On" else "Off", "") {
      prefs.autoDowngrade = !prefs.autoDowngrade
    }
    val helperWhy = app.hdrtube.decoder.DecoderHelper.unavailableReason(this)
    row("64-bit decoder process", when {
      helperWhy != null -> "Not used ($helperWhy)"
      prefs.use64BitDecoder -> "On"
      else -> "Off"
    }, "On a Shield TV the app runs as 32-bit code; decoding in a separate 64-bit process is 20-35% faster. Turn off only to troubleshoot.") {
      prefs.use64BitDecoder = !prefs.use64BitDecoder
    }
    row("Stats overlay", if (prefs.showStats) "On" else "Off", "Also toggled in the player with the Menu / Info key.") {
      prefs.showStats = !prefs.showStats
    }
    list.getChildAt(1)?.requestFocus()
  }

  private fun row(title: String, value: String, help: String, onClick: () -> Unit) {
    val b = Button(this).apply {
      text = "$title:  $value"
      isAllCaps = false
      textSize = 17f
      setTextColor(Color.WHITE)
      background = getDrawable(R.drawable.button_bg)
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)).apply { topMargin = dp(16) }
      setPadding(dp(24), 0, dp(24), 0)
      setOnClickListener {
        onClick()
        val idx = list.indexOfChild(this)
        render()
        list.getChildAt(idx)?.requestFocus()
      }
    }
    list.addView(b)
    if (help.isNotEmpty()) list.addView(TextView(this).apply {
      text = help
      setTextColor(0x99FFFFFF.toInt())
      setPadding(dp(24), dp(4), 0, 0)
    })
  }
}
