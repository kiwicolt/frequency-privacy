package app.hdrtube.util

import android.content.Context
import android.content.SharedPreferences
import app.hdrtube.render.HdrVideoView

enum class CodecPreference(val label: String) {
  // Order matters only for display; AV1 is the default. Measured with the
  // app's own decoders: on real YouTube 1080p60 HDR streams dav1d needs about
  // half the CPU per frame that ffvp9 does, and 1.6x less on ARM cores.
  AV1_FIRST("AV1 first (fastest to decode)"),
  VP9_FIRST("VP9 first"),
  VP9_ONLY("VP9 only"),
  AV1_ONLY("AV1 only"),
}

class Prefs(context: Context) {
  private val sp: SharedPreferences = context.getSharedPreferences("hdrtube", Context.MODE_PRIVATE)

  /** Highest HDR resolution to request. 1080p is what the Shield's CPU sustains. */
  var maxHeight: Int
    get() = sp.getInt("maxHeight", 1080)
    set(v) = sp.edit().putInt("maxHeight", v).apply()

  var codec: CodecPreference
    get() = runCatching { CodecPreference.valueOf(sp.getString("codec", null) ?: "") }
      .getOrDefault(CodecPreference.AV1_FIRST)
    set(v) = sp.edit().putString("codec", v.name).apply()

  var output: HdrVideoView.OutputPreference
    get() = runCatching { HdrVideoView.OutputPreference.valueOf(sp.getString("output", null) ?: "") }
      .getOrDefault(HdrVideoView.OutputPreference.AUTO)
    set(v) = sp.edit().putString("output", v.name).apply()

  /** 0 = one per CPU core. */
  var threads: Int
    get() = sp.getInt("threads", 0)
    set(v) = sp.edit().putInt("threads", v).apply()

  var filmGrain: Boolean
    get() = sp.getBoolean("filmGrain", true)
    set(v) = sp.edit().putBoolean("filmGrain", v).apply()

  var autoDowngrade: Boolean
    get() = sp.getBoolean("autoDowngrade", true)
    set(v) = sp.edit().putBoolean("autoDowngrade", v).apply()

  var hdrOnlySearch: Boolean
    get() = sp.getBoolean("hdrOnlySearch", true)
    set(v) = sp.edit().putBoolean("hdrOnlySearch", v).apply()

  /** Decode in the 64-bit helper process when the app itself runs 32-bit. */
  var use64BitDecoder: Boolean
    get() = sp.getBoolean("use64BitDecoder", true)
    set(v) = sp.edit().putBoolean("use64BitDecoder", v).apply()

  /** Set once playback has switched codec automatically, so it never flip-flops. */
  var codecAutoSwitched: Boolean
    get() = sp.getBoolean("codecAutoSwitched", false)
    set(v) = sp.edit().putBoolean("codecAutoSwitched", v).apply()

  var showStats: Boolean
    get() = sp.getBoolean("statsOverlay", false)
    set(v) = sp.edit().putBoolean("statsOverlay", v).apply()
}
