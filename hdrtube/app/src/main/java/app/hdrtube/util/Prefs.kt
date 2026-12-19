package app.hdrtube.util

import android.content.Context
import android.content.SharedPreferences
import app.hdrtube.render.HdrVideoView

enum class CodecPreference(val label: String) {
  /** Picks per CPU: see [CpuInfo.prefersVp9]. */
  AUTO("Automatic (fastest for this device)"),
  AV1_FIRST("AV1 first"),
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

  // New key: earlier builds could store an automatically chosen codec here.
  var codec: CodecPreference
    get() = runCatching { CodecPreference.valueOf(sp.getString("codecPref", null) ?: "") }
      .getOrDefault(CodecPreference.AUTO)
    set(v) = sp.edit().putString("codecPref", v.name).apply()

  /** [codec] with AUTO resolved for this device. */
  val effectiveCodec: CodecPreference
    get() = codec.let { if (it == CodecPreference.AUTO) CpuInfo.autoCodec() else it }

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

  /** Show HDR frames through the display hardware (10-bit RGB layer) rather than the GPU. */
  /** 10-bit window buffers without EGL (HdrVideoView.preferDirect). New key: the default changed. */
  var directDisplay: Boolean
    get() = sp.getBoolean("tenBitBuffers", true)
    set(v) = sp.edit().putBoolean("tenBitBuffers", v).apply()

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

  var showStats: Boolean
    get() = sp.getBoolean("statsOverlay", false)
    set(v) = sp.edit().putBoolean("statsOverlay", v).apply()
}

/** CPU facts that decide which software decoder is faster. */
object CpuInfo {
  /**
   * ARM part numbers of older cores where ffvp9 beats dav1d. Measured on a
   * Shield TV 2019 (Cortex-A57, part 0xd07), real YouTube 1080p60 HDR, 4 threads:
   * VP9 98 fps vs AV1 74 fps. On newer cores (e.g. Neoverse N2) AV1 is ~1.6x
   * faster, so they keep AV1.
   */
  private val VP9_FASTER_PARTS = setOf(0xd03 /* A53 */, 0xd04 /* A35 */, 0xd07 /* A57 */)

  val cpuParts: Set<Int> by lazy {
    runCatching {
      java.io.File("/proc/cpuinfo").readLines()
        .filter { it.startsWith("CPU part") }
        .mapNotNull { it.substringAfter(':').trim().removePrefix("0x").toIntOrNull(16) }
        .toSet()
    }.getOrDefault(emptySet())
  }

  fun autoCodec(): CodecPreference =
    if (cpuParts.isNotEmpty() && cpuParts.all { it in VP9_FASTER_PARTS }) CodecPreference.VP9_FIRST
    else CodecPreference.AV1_FIRST
}
