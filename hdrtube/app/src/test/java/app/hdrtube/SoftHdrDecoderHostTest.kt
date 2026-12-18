package app.hdrtube

import androidx.media3.common.C
import androidx.media3.decoder.VideoDecoderOutputBuffer
import app.hdrtube.decoder.ColorHints
import app.hdrtube.decoder.DecoderConfig
import app.hdrtube.decoder.HdrFrame
import app.hdrtube.decoder.NativeDecoder
import app.hdrtube.decoder.SoftHdrDecoder
import app.hdrtube.decoder.Transfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Drives SoftHdrDecoder the way DecoderVideoRenderer does, against a host
 * (Linux) build of libsoftdec.so, and checks every frame against a reference
 * decode. Needs:
 *   -Dhdrtube.hostlib=/path/libsoftdec.so
 *   -Dhdrtube.clip.vp9=clip.ivf -Dhdrtube.ref.vp9=clip.yuv (yuv420p10le, same for av1)
 */
class SoftHdrDecoderHostTest {
  private class Case(val codec: Int, val frames: List<ByteArray>, val refMd5: List<String>, val w: Int, val h: Int)

  private fun load(name: String, codec: Int): Case {
    val lib = System.getProperty("hdrtube.hostlib")
    val clip = System.getProperty("hdrtube.clip.$name")
    val ref = System.getProperty("hdrtube.ref.$name")
    assumeTrue(lib != null && clip != null && ref != null)
    System.load(lib!!)
    val data = File(clip!!).readBytes()
    val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val w = bb.getShort(12).toInt()
    val h = bb.getShort(14).toInt()
    var pos = bb.getShort(6).toInt()
    val frames = ArrayList<ByteArray>()
    while (pos + 12 <= data.size) {
      val n = bb.getInt(pos); pos += 12
      frames.add(data.copyOfRange(pos, pos + n)); pos += n
    }
    val frameBytes = w * h * 2 * 3 / 2
    val refMd5 = File(ref!!).inputStream().use { ins ->
      generateSequence { ins.readNBytes(frameBytes).takeIf { it.size == frameBytes } }
        .map { md5(it) }.toList()
    }
    assertEquals(frames.size, refMd5.size)
    return Case(codec, frames, refMd5, w, h)
  }

  private fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }

  private fun frameMd5(o: VideoDecoderOutputBuffer): String {
    val out = java.io.ByteArrayOutputStream()
    // Playback frames keep the decoder's own picture (zero-copy); copy it out to hash it.
    assertTrue((o as HdrFrame).copyToYuvPlanes())
    val planes = o.yuvPlanes!!
    val strides = o.yuvStrides!!
    for (p in 0..2) {
      val pw = if (p == 0) o.width else (o.width + 1) / 2
      val ph = if (p == 0) o.height else (o.height + 1) / 2
      val row = ByteArray(pw * 2)
      for (y in 0 until ph) {
        val b = planes[p].duplicate()
        b.position(y * strides[p])
        b.get(row)
        out.write(row)
      }
    }
    return md5(out.toByteArray())
  }

  private val frameDurUs = 16_667L

  /** Feeds frames [from, to) then optionally EOS; collects outputs until EOS or count reached. */
  private fun run(
    dec: SoftHdrDecoder, c: Case, from: Int, sendEos: Boolean, stopAfterOutputs: Int = Int.MAX_VALUE,
    skipped: IntArray = IntArray(1),
  ): List<Pair<Long, String>> {
    val outs = ArrayList<Pair<Long, String>>()
    var i = from
    var eosQueued = false
    val deadline = System.currentTimeMillis() + 120_000
    while (System.currentTimeMillis() < deadline) {
      if (!eosQueued) {
        val ib = dec.dequeueInputBuffer()
        if (ib != null) {
          if (i < c.frames.size) {
            val f = c.frames[i]
            ib.ensureSpaceForWrite(f.size)
            ib.data!!.put(f)
            ib.timeUs = i * frameDurUs
            if (i == from) ib.addFlag(C.BUFFER_FLAG_FIRST_SAMPLE)
            ib.flip()
            i++
          } else if (sendEos) {
            ib.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
            eosQueued = true
          } else {
            // keep it: return by queueing nothing is not allowed, so mark EOS-less wait
            ib.clear(); ib.flip(); ib.timeUs = Long.MIN_VALUE
            eosQueued = true // stop feeding
            dec.queueInputBuffer(ib.also { it.addFlag(C.BUFFER_FLAG_END_OF_STREAM) })
            continue
          }
          dec.queueInputBuffer(ib)
        }
      }
      val ob = dec.dequeueOutputBuffer()
      if (ob == null) { Thread.sleep(1); continue }
      skipped[0] += ob.skippedOutputBufferCount
      if (ob.isEndOfStream) { ob.release(); break }
      assertEquals(c.w, ob.width)
      assertEquals(C.VIDEO_OUTPUT_MODE_YUV, ob.mode)
      assertEquals(Transfer.PQ, (ob as HdrFrame).transfer)
      outs.add(ob.timeUs to frameMd5(ob))
      ob.release()
      if (outs.size >= stopAfterOutputs) break
    }
    return outs
  }

  private fun newDecoder(c: Case, threads: Int) = SoftHdrDecoder(
    c.codec, DecoderConfig(threads = threads, helperPath = System.getProperty("hdrtube.helper")), 1 shl 20,
    ColorHints(Transfer.PQ, bt2020 = true, fullRange = false, hdrInfo = null),
  ).also {
    it.outputMode = C.VIDEO_OUTPUT_MODE_YUV
    // With a helper configured, decoding must really happen in it (no silent fallback).
    assertEquals(it.helperError, System.getProperty("hdrtube.helper") != null, it.isRemote)
    println("decoder: ${it.name}")
  }

  private fun checkAll(c: Case, outs: List<Pair<Long, String>>, firstFrame: Int) {
    val expected = (firstFrame until c.frames.size).map { it * frameDurUs to c.refMd5[it] }
    assertEquals(expected.size, outs.size)
    for (k in expected.indices) {
      assertEquals("pts of output $k", expected[k].first, outs[k].first)
      assertEquals("frame ${firstFrame + k} pixels", expected[k].second, outs[k].second)
    }
  }

  private fun fullDecode(name: String, codec: Int) {
    val c = load(name, codec)
    for (threads in listOf(1, 4)) {
      val dec = newDecoder(c, threads)
      try {
        val t0 = System.nanoTime()
        val outs = run(dec, c, 0, sendEos = true)
        val fps = outs.size / ((System.nanoTime() - t0) / 1e9)
        println("$name threads=$threads: ${outs.size} frames, %.1f fps on this host".format(fps))
        checkAll(c, outs, 0)
      } finally {
        dec.release()
      }
    }
  }

  private fun flushAndSeek(name: String, codec: Int) {
    val c = load(name, codec)
    val dec = newDecoder(c, 4)
    try {
      // Decode part of the stream, abandon it mid-flight, flush, then "seek":
      // restart at the keyframe (frame 0) with an output start time at frame 30.
      val partial = run(dec, c, 0, sendEos = false, stopAfterOutputs = 40)
      assertEquals(40, partial.size)
      dec.flush()
      dec.setOutputStartTimeUs(30 * frameDurUs)
      val skipped = IntArray(1)
      val outs = run(dec, c, 0, sendEos = true, skipped = skipped)
      checkAll(c, outs, 30)
      assertEquals(30, skipped[0])
      println("$name flush/seek OK: ${outs.size} frames after seek, ${skipped[0]} skipped")
    } finally {
      dec.release()
    }
  }

  @Test fun vp9FullDecode() = fullDecode("vp9", NativeDecoder.CODEC_VP9)
  @Test fun av1FullDecode() = fullDecode("av1", NativeDecoder.CODEC_AV1)
  @Test fun vp9FlushAndSeek() = flushAndSeek("vp9", NativeDecoder.CODEC_VP9)
  @Test fun av1FlushAndSeek() = flushAndSeek("av1", NativeDecoder.CODEC_AV1)
}
