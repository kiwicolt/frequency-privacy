package app.hdrtube.decoder

import android.content.Context
import androidx.media3.decoder.VideoDecoderOutputBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Decodes the bundled 1080p 10-bit clips (assets/bench_*.ivf) as fast as
 * possible, including the copy into the output buffer the player does.
 */
object Benchmark {
  private data class Clip(val asset: String, val codec: Int, val label: String)

  private val clips = listOf(
    Clip("bench_vp9_1080p60_10bit.ivf", NativeDecoder.CODEC_VP9, "VP9 Profile 2, 1080p 10-bit"),
    Clip("bench_av1_1080p60_10bit.ivf", NativeDecoder.CODEC_AV1, "AV1 Main 10, 1080p 10-bit"),
  )

  fun runAll(context: Context): String {
    if (!NativeDecoder.isAvailable) return "Native library not loaded."
    val sb = StringBuilder()
    val cores = Runtime.getRuntime().availableProcessors()
    for (clip in clips) {
      val frames = try {
        readIvf(context.assets.open(clip.asset).use { it.readBytes() })
      } catch (e: Exception) {
        sb.append("${clip.label}: missing asset\n"); continue
      }
      for (threads in listOf(cores, maxOf(1, cores / 2))) {
        decode(clip.codec, frames, threads) // warm-up
        val fps = decode(clip.codec, frames, threads)
        sb.append(String.format(Locale.US, "%-30s threads=%d  %6.1f fps  %s\n", clip.label, threads, fps,
          when {
            fps >= 66 -> "OK for 60 fps"
            fps >= 33 -> "OK for 24/30 fps, too slow for 60"
            else -> "too slow at this resolution"
          }))
      }
    }
    sb.append("\nThe clips are synthetic; real YouTube streams can be heavier or lighter.\n")
    sb.append("Leave ~10% headroom: decoding competes with audio, networking and the UI.\n")
    return sb.toString()
  }

  private fun decode(codec: Int, frames: List<ByteBuffer>, threads: Int): Double {
    val ctx = NativeDecoder.nOpen(codec, threads, threads, true, 0, null)
    if (ctx == 0L) return 0.0
    val out = HdrFrame { }
    val meta = IntArray(NativeDecoder.META_COUNT)
    val pts = LongArray(1)
    var decoded = 0
    val t0 = System.nanoTime()
    try {
      for ((i, f) in frames.withIndex()) {
        while (true) {
          val st = NativeDecoder.nSend(ctx, f, 0, f.limit(), i * 16_667L)
          if (st == NativeDecoder.OK) break
          if (st != NativeDecoder.AGAIN) return 0.0
          if (NativeDecoder.nReceive(ctx, out, meta, pts) == NativeDecoder.OK) decoded++
        }
        while (NativeDecoder.nReceive(ctx, out, meta, pts) == NativeDecoder.OK) decoded++
      }
      NativeDecoder.nDrain(ctx)
      while (true) {
        val st = NativeDecoder.nReceive(ctx, out, meta, pts)
        if (st == NativeDecoder.OK) decoded++ else if (st == NativeDecoder.AGAIN) Thread.sleep(1) else break
      }
    } finally {
      NativeDecoder.nClose(ctx)
    }
    val secs = (System.nanoTime() - t0) / 1e9
    return decoded / secs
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
