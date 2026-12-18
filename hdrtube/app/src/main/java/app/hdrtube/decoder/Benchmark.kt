package app.hdrtube.decoder

import android.content.Context
import android.media.MediaExtractor
import app.hdrtube.net.Http
import app.hdrtube.util.CodecPreference
import app.hdrtube.yt.YouTube
import okhttp3.Request
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Measures how fast this device decodes 1080p60 HDR, the way the player
 * does it (frame-threaded, zero-copy), for each codec, both in this process
 * and in the 64-bit helper process. Prefers real YouTube HDR streams (the
 * first seconds of a 1080p60 HDR video, downloaded once); falls back to the
 * bundled synthetic clips, which are much harder to decode than typical
 * YouTube content.
 */
object Benchmark {
  /** "COSTA RICA IN 4K 60fps HDR (ULTRA HD)": HDR in both AV1 and VP9. */
  const val DEFAULT_VIDEO = "LXb3EKWsInQ"
  private const val DOWNLOAD_BYTES = 6_000_000L
  private const val SECONDS_PER_RUN = 4.0

  data class Measurement(val codec: Int, val helper: Boolean, val fps: Double) {
    val label get() = (if (codec == NativeDecoder.CODEC_AV1) "AV1" else "VP9") +
      if (helper) ", 64-bit process" else ", in-process"
  }

  data class Result(val report: String, val best: Measurement?, val realContent: Boolean) {
    /** The codec preference and helper setting that won. */
    val recommendedCodec get() = if (best?.codec == NativeDecoder.CODEC_VP9) CodecPreference.VP9_FIRST else CodecPreference.AV1_FIRST
    val recommendedHelper get() = best?.helper ?: false

    /** Highest resolution likely to hold 60 fps, from 1080p throughput. */
    val recommendedMaxHeight: Int get() {
      val fps = best?.fps ?: return 1080
      return when {
        fps >= 66 * 1.78 * 1.1 -> 1440  // 1440p has 1.78x the pixels; keep 10% headroom
        fps >= 66 -> 1080
        else -> 720
      }
    }
  }

  private class Clip(val codec: Int, val label: String, val frames: List<ByteBuffer>)

  fun run(context: Context, progress: (String) -> Unit = {}): Result {
    if (!NativeDecoder.isAvailable) return Result("Native library not loaded.", null, false)
    val sb = StringBuilder()
    val cores = Runtime.getRuntime().availableProcessors()
    val helper = DecoderHelper.pathIfUseful(context)

    progress("Downloading the first seconds of a YouTube HDR video…")
    var clips = runCatching { realClips(context) }.getOrElse { e ->
      sb.append("Real YouTube streams unavailable (${e.message ?: e.javaClass.simpleName}); using synthetic clips.\n")
      emptyList()
    }
    val real = clips.isNotEmpty()
    if (!real) clips = syntheticClips(context)
    sb.append(if (real) "Content: real YouTube 1080p60 HDR streams ($DEFAULT_VIDEO)\n"
              else "Content: synthetic 1080p60 10-bit clips (harder than typical YouTube video)\n")
    sb.append("Threads: $cores, pipeline depth: $cores\n")
    sb.append("64-bit process: ${DecoderHelper.unavailableReason(context) ?: "available"}\n\n")

    val results = ArrayList<Measurement>()
    for (clip in clips) {
      for (useHelper in listOf(false, true)) {
        if (useHelper && helper == null) continue
        val mode = if (useHelper) "64-bit process" else "in-process"
        progress("Decoding ${clip.label} ($mode)…")
        val fps = decode(clip, cores, if (useHelper) helper else null)
        if (fps == null) {
          sb.append(String.format(Locale.US, "%-34s %-15s failed to start\n", clip.label, mode))
          continue
        }
        results += Measurement(clip.codec, useHelper, fps)
        sb.append(String.format(Locale.US, "%-34s %-15s %6.1f fps  %s\n", clip.label, mode, fps, verdict(fps)))
      }
    }
    val best = results.maxByOrNull { it.fps }
    if (best != null) {
      sb.append("\nFastest: ${best.label}, ${String.format(Locale.US, "%.0f", best.fps)} fps at 1080p.\n")
    }
    sb.append("Leave ~10% headroom: decoding competes with audio, networking and the UI.\n")
    return Result(sb.toString(), best, real)
  }

  private fun verdict(fps: Double) = when {
    fps >= 66 -> "OK for 1080p60"
    fps >= 33 -> "OK for 1080p30, too slow for 60"
    else -> "too slow at 1080p"
  }

  /** Decodes the clip repeatedly for a few seconds; frames per second, or null if it can't open. */
  private fun decode(clip: Clip, threads: Int, helperPath: String?): Double? {
    val ctx = NativeDecoder.nOpen(clip.codec, threads, threads, true, 0, helperPath)
    if (ctx == 0L) return null
    if (helperPath != null && !NativeDecoder.nIsRemote(ctx)) {
      NativeDecoder.nClose(ctx)
      return null
    }
    val meta = IntArray(NativeDecoder.META_COUNT)
    val pts = LongArray(1)
    val handle = LongArray(1)
    var decoded = 0L
    fun pull(): Boolean {
      if (NativeDecoder.nReceiveHeld(ctx, meta, pts, handle) != NativeDecoder.OK) return false
      NativeDecoder.nReleaseHeld(handle[0])
      decoded++
      return true
    }
    try {
      // Warm-up pass (thread start-up, page faults) is not timed.
      decodeOnce(ctx, clip) { pull() }
      drain(ctx, meta, pts, handle) {}
      NativeDecoder.nFlush(ctx)
      decoded = 0
      val t0 = System.nanoTime()
      while ((System.nanoTime() - t0) / 1e9 < SECONDS_PER_RUN) {
        decodeOnce(ctx, clip) { pull() }
        drain(ctx, meta, pts, handle) { decoded++ }
        NativeDecoder.nFlush(ctx)
      }
      return decoded / ((System.nanoTime() - t0) / 1e9)
    } finally {
      NativeDecoder.nClose(ctx)
    }
  }

  /** Signals end of stream and collects every remaining picture. */
  private inline fun drain(ctx: Long, meta: IntArray, pts: LongArray, handle: LongArray, onFrame: () -> Unit) {
    NativeDecoder.nDrain(ctx)
    while (true) {
      when (NativeDecoder.nReceiveHeld(ctx, meta, pts, handle)) {
        NativeDecoder.OK -> { NativeDecoder.nReleaseHeld(handle[0]); onFrame() }
        NativeDecoder.AGAIN -> Thread.sleep(0, 200_000)
        else -> return
      }
    }
  }

  private inline fun decodeOnce(ctx: Long, clip: Clip, pull: () -> Boolean) {
    for ((i, f) in clip.frames.withIndex()) {
      while (true) {
        val st = NativeDecoder.nSend(ctx, f, 0, f.limit(), i * 16_667L)
        if (st == NativeDecoder.OK) break
        if (st != NativeDecoder.AGAIN) return
        if (!pull()) Thread.sleep(0, 200_000)
      }
      while (pull()) Unit
    }
  }

  // ---- Content -------------------------------------------------------------

  /** First ~6 MB of the AV1 (itag 699) and VP9.2 (itag 335) 1080p60 HDR streams, cached. */
  private fun realClips(context: Context): List<Clip> {
    val dir = File(context.cacheDir, "bench").apply { mkdirs() }
    val wanted = listOf(
      Triple(699, NativeDecoder.CODEC_AV1, "AV1 1080p60 HDR (YouTube)"),
      Triple(335, NativeDecoder.CODEC_VP9, "VP9.2 1080p60 HDR (YouTube)"),
    )
    val files = wanted.associate { (itag, _, _) -> itag to File(dir, "$DEFAULT_VIDEO-$itag.bin") }
    if (files.values.any { it.length() < DOWNLOAD_BYTES / 2 }) {
      val d = YouTube.details(DEFAULT_VIDEO)
      for ((itag, _, _) in wanted) {
        val f = d.formats.firstOrNull { it.itag == itag && !it.isDrc } ?: error("itag $itag not offered")
        download(f.url, minOf(f.contentLength, DOWNLOAD_BYTES), files.getValue(itag))
      }
    }
    return wanted.map { (itag, codec, label) -> Clip(codec, label, demux(files.getValue(itag))) }
  }

  private fun download(url: String, bytes: Long, to: File) {
    val tmp = File(to.path + ".part")
    tmp.outputStream().use { os ->
      var pos = 0L
      while (pos < bytes) {
        val end = minOf(pos + 1_000_000L, bytes) - 1
        val req = Request.Builder().url(url).header("Range", "bytes=$pos-$end").build()
        Http.client.newCall(req).execute().use { r ->
          check(r.isSuccessful) { "HTTP ${r.code}" }
          os.write(r.body!!.bytes())
        }
        pos = end + 1
      }
    }
    tmp.renameTo(to)
  }

  /** Video samples of a (possibly truncated) MP4/WebM file. */
  private fun demux(file: File): List<ByteBuffer> {
    val ex = MediaExtractor()
    try {
      ex.setDataSource(file.path)
      val track = (0 until ex.trackCount).firstOrNull {
        ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
      } ?: error("no video track")
      ex.selectTrack(track)
      val buf = ByteBuffer.allocate(4 shl 20)
      val frames = ArrayList<ByteBuffer>()
      while (true) {
        buf.clear()
        val n = ex.readSampleData(buf, 0)
        if (n < 0) break
        val f = ByteBuffer.allocateDirect(n)
        buf.limit(n)
        f.put(buf).flip()
        frames += f
        if (!ex.advance()) break
      }
      check(frames.size >= 60) { "only ${frames.size} frames" }
      return frames
    } finally {
      ex.release()
    }
  }

  private fun syntheticClips(context: Context): List<Clip> = listOf(
    Triple("bench_av1_1080p60_10bit.ivf", NativeDecoder.CODEC_AV1, "AV1 1080p60 10-bit (synthetic)"),
    Triple("bench_vp9_1080p60_10bit.ivf", NativeDecoder.CODEC_VP9, "VP9 1080p60 10-bit (synthetic)"),
  ).mapNotNull { (asset, codec, label) ->
    runCatching { Clip(codec, label, readIvf(context.assets.open(asset).use { it.readBytes() })) }.getOrNull()
  }

  private fun readIvf(data: ByteArray): List<ByteBuffer> {
    val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val headerLen = bb.getShort(6).toInt()
    var pos = headerLen
    val frames = ArrayList<ByteBuffer>()
    while (pos + 12 <= data.size) {
      val size = bb.getInt(pos)
      pos += 12
      if (size <= 0 || pos + size > data.size) break
      val f = ByteBuffer.allocateDirect(size)
      f.put(data, pos, size).flip()
      frames.add(f)
      pos += size
    }
    return frames
  }
}
