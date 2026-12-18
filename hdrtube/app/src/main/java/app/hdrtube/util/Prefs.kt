package app.hdrtube.util

import android.content.Context
import android.content.SharedPreferences
import app.hdrtube.render.HdrVideoView

enum class CodecPreference(val label: String) {
  VP9_FIRST("VP9 first (fastest to decode)"),
  AV1_FIRST("AV1 first (better quality per bit)"),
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
      .getOrDefault(CodecPreference.VP9_FIRST)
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

  var showStats: Boolean
    get() = sp.getBoolean("showStats", false)
    set(v) = sp.edit().putBoolean("showStats", v).apply()
}
