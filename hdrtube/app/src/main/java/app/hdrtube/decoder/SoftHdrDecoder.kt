package app.hdrtube.decoder

import androidx.media3.common.C
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import android.os.Process
import java.util.concurrent.Executor
import java.util.concurrent.SynchronousQueue

/** Decoder settings chosen by the user / the device benchmark. */
data class DecoderConfig(
  val threads: Int = Runtime.getRuntime().availableProcessors(),
  /**
   * FFmpeg VP9 frame threads. More frames in flight than cores fills the
   * stalls where a frame waits on its reference: on a Shield TV (4 cores),
   * the heaviest 10 s of a demanding 1080p60 HDR clip decoded at 66 fps with
   * 4 threads, 76 with 6 and 78 with 8.
   */
  val vp9Threads: Int = (2 * Runtime.getRuntime().availableProcessors()).coerceIn(4, 8),
  /**
   * dav1d's frame pipeline depth (frames decoded in parallel). dav1d's own
   * default for 4 threads is 2; one frame per thread measured 32-39% faster
   * on ARM cores, at the cost of a few frames of latency and memory.
   */
  val av1MaxFrameDelay: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
  val av1FilmGrain: Boolean = true,
  /** See SdOptions.skip_filters: 0 exact, 1/2 skip in-loop filters to save CPU. */
  val skipFilters: Int = 0,
  /**
   * Path of the 64-bit decoder helper executable, or null to decode in this
   * process. See [DecoderHelper]. Falls back to in-process if it can't start.
   */
  val helperPath: String? = null,
  val inputBuffers: Int = 8,
  /**
   * Decoded frames that can wait for display. Must comfortably exceed the
   * frame pipeline depth: with 6, dav1d (4 frames in flight) was starved on a
   * Shield TV, leaving half the CPU idle while frames were dropped.
   */
  val outputBuffers: Int = 16,
)

/** Colour description from the container / manifest, used when the bitstream has none. */
data class ColorHints(
  val transfer: Transfer,
  val bt2020: Boolean,
  val fullRange: Boolean,
  val hdrInfo: HdrStaticInfo?,
)

/**
 * Asynchronous Media3 [Decoder] around the native dav1d / ffvp9 decoders.
 *
 * Unlike Media3's SimpleDecoder (strictly one output per input), this runs a
 * send/receive loop so the decoders can use frame threading: on the 4-core
 * Tegra X1+ that is what makes 1080p 10-bit decode in real time.
 */
class SoftHdrDecoder(
  private val codec: Int,
  config: DecoderConfig,
  initialInputSize: Int,
  @Volatile var colorHints: ColorHints,
) : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, SoftDecoderException> {

  private val lock = Object()
  private val nativeLock = Object()
  @Volatile private var ctx: Long = 0L

  private val availableInputs = ArrayDeque<DecoderInputBuffer>()
  private val queuedInputs = ArrayDeque<DecoderInputBuffer>()
  private val availableOutputs = ArrayDeque<HdrFrame>()
  private val queuedOutputs = ArrayDeque<HdrFrame>()
  private val firstSampleTimes = HashSet<Long>()
  private var dequeuedInput: DecoderInputBuffer? = null
  private var exception: SoftDecoderException? = null
  private var released = false
  private var draining = false
  private var ended = false
  private var skippedOutputs = 0
  @Volatile private var flushGeneration = 0
  @Volatile private var outputStartTimeUs = C.TIME_UNSET
  @Volatile var outputMode: Int = C.VIDEO_OUTPUT_MODE_NONE

  private var callback: Decoder.Callback? = null
  private var callbackExecutor: Executor? = null

  private val meta = IntArray(NativeDecoder.META_COUNT)
  private val ptsOut = LongArray(1)
  private val thread: Thread

  /** Frames decoded since creation (for the stats overlay). */
  @Volatile var decodedFrames = 0L
    private set
  // Where the decode thread spends time it isn't decoding (diagnostics).
  @Volatile private var waitNoInputNs = 0L
  @Volatile private var waitNoOutputNs = 0L
  @Volatile private var againSleeps = 0L
  @Volatile private var aheadSum = 0L
  @Volatile private var aheadCount = 0L

  /** "in Xms out Yms again Z ahead A" since the last call; resets the counters. */
  fun takeWaitStats(): String {
    val s = String.format(java.util.Locale.US, "waits: no-input %dms, no-output-slot %dms, decoder-full %d, ahead %.1f frames",
      waitNoInputNs / 1_000_000, waitNoOutputNs / 1_000_000, againSleeps,
      if (aheadCount > 0) aheadSum.toDouble() / aheadCount else 0.0)
    waitNoInputNs = 0; waitNoOutputNs = 0; againSleeps = 0; aheadSum = 0; aheadCount = 0
    return s
  }

  /** Why the helper process couldn't be used, if it was requested and failed. */
  @Volatile var helperError: String? = null
    private set

  val isRemote: Boolean get() = NativeDecoder.nIsRemote(ctx)

  private val handleOut = LongArray(1)

  init {
    // The decoder is opened on its own thread, after lowering that thread's
    // nice value: dav1d and FFmpeg create their worker threads inside open,
    // and Linux threads inherit the creator's priority. This puts all decode
    // workers at DISPLAY priority: above ordinary app work, below audio and
    // below the GL render thread (URGENT_DISPLAY), so presenting a decoded
    // frame on time is never starved by decoding the next ones.
    val openThreads = if (codec == NativeDecoder.CODEC_VP9) config.vp9Threads else config.threads
    val opened = SynchronousQueue<Long>()
    thread = Thread({
      runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
      var c = 0L
      if (config.helperPath != null) {
        c = NativeDecoder.nOpen(codec, openThreads, config.av1MaxFrameDelay, config.av1FilmGrain,
          config.skipFilters, config.helperPath)
        if (c == 0L) {
          helperError = NativeDecoder.nOpenError()
          android.util.Log.w("HdrTube", "64-bit decoder process unavailable, decoding in-process: $helperError")
        }
      }
      if (c == 0L) {
        c = NativeDecoder.nOpen(codec, openThreads, config.av1MaxFrameDelay, config.av1FilmGrain,
          config.skipFilters, null)
      }
      ctx = c
      opened.put(c)
      if (c != 0L) runLoop()
    }, "HdrTube:SoftDecoder")
    thread.start()
    if (opened.take() == 0L) throw SoftDecoderException("Failed to open decoder: ${NativeDecoder.nOpenError()}")
    repeat(config.inputBuffers) {
      val b = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
      b.ensureSpaceForWrite(initialInputSize)
      availableInputs.addLast(b)
    }
    repeat(config.outputBuffers) {
      availableOutputs.addLast(HdrFrame { releaseOutputBuffer(it as HdrFrame) })
    }
  }

  override fun getName(): String =
    (if (codec == NativeDecoder.CODEC_AV1) "dav1d-" else "ffvp9-") + NativeDecoder.nBackendVersion(ctx)

  override fun setOutputStartTimeUs(outputStartTimeUs: Long) {
    this.outputStartTimeUs = outputStartTimeUs
  }

  override fun setCallback(callback: Decoder.Callback, executor: Executor) {
    synchronized(lock) {
      this.callback = callback
      this.callbackExecutor = executor
    }
  }

  override fun dequeueInputBuffer(): DecoderInputBuffer? = synchronized(lock) {
    exception?.let { throw it }
    check(dequeuedInput == null)
    availableInputs.removeLastOrNull()?.also { dequeuedInput = it }
  }

  override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) = synchronized(lock) {
    exception?.let { throw it }
    check(inputBuffer === dequeuedInput)
    queuedInputs.addLast(inputBuffer)
    dequeuedInput = null
    lock.notifyAll()
  }

  /** Decoded frames waiting for the renderer. */
  val queuedOutputCount: Int get() = synchronized(lock) { queuedOutputs.size }

  override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? = synchronized(lock) {
    exception?.let { throw it }
    aheadSum += queuedOutputs.size; aheadCount++
    queuedOutputs.removeFirstOrNull()
  }

  override fun flush() {
    synchronized(lock) {
      flushGeneration++
      while (queuedInputs.isNotEmpty()) recycleInput(queuedInputs.removeFirst())
      dequeuedInput?.let { recycleInput(it) }
      dequeuedInput = null
      while (queuedOutputs.isNotEmpty()) queuedOutputs.removeFirst().release()
      firstSampleTimes.clear()
      draining = false
      ended = false
      skippedOutputs = 0
    }
    synchronized(nativeLock) { NativeDecoder.nFlush(ctx) }
  }

  override fun release() {
    synchronized(lock) {
      released = true
      lock.notifyAll()
    }
    try {
      thread.join()
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    }
    synchronized(nativeLock) { NativeDecoder.nClose(ctx) }
  }

  private fun releaseOutputBuffer(buffer: HdrFrame) = synchronized(lock) {
    buffer.releaseNativePicture()
    buffer.clear()
    availableOutputs.addLast(buffer)
    lock.notifyAll()
  }

  private fun recycleInput(buffer: DecoderInputBuffer) {
    buffer.clear()
    availableInputs.addLast(buffer)
  }

  private fun notifyInputAvailable() {
    val cb = callback ?: return
    callbackExecutor?.execute { cb.onInputBufferAvailable() }
  }

  private fun notifyOutputAvailable() {
    val cb = callback ?: return
    callbackExecutor?.execute { cb.onOutputBufferAvailable() }
  }

  private fun canWork(): Boolean =
    availableOutputs.isNotEmpty() && !ended && (queuedInputs.isNotEmpty() || draining)

  private fun runLoop() {
    while (true) {
      val out: HdrFrame
      val input: DecoderInputBuffer?
      val generation: Int
      val isDraining: Boolean
      synchronized(lock) {
        while (!released && exception == null && !canWork()) {
          val noOutput = availableOutputs.isEmpty()
          val t0 = System.nanoTime()
          lock.wait()
          val dt = System.nanoTime() - t0
          if (noOutput) waitNoOutputNs += dt else waitNoInputNs += dt
        }
        if (released || exception != null) return
        out = availableOutputs.removeFirst()
        input = if (draining) null else queuedInputs.firstOrNull()
        generation = flushGeneration
        isDraining = draining
      }
      var keepOut = false
      var idle = false
      try {
        synchronized(nativeLock) {
          if (generation != flushGeneration) return@synchronized
          when (val st = NativeDecoder.nReceiveHeld(ctx, meta, ptsOut, handleOut)) {
            NativeDecoder.OK -> {
              decodedFrames++
              out.nativePicture = handleOut[0]
              keepOut = publishFrame(out, generation)
              return@synchronized
            }
            NativeDecoder.EOF -> {
              out.init(C.TIME_END_OF_SOURCE, outputMode, null)
              out.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
              keepOut = publish(out, generation) { ended = true; draining = false }
              return@synchronized
            }
            NativeDecoder.AGAIN -> Unit
            NativeDecoder.UNSUPPORTED_LAYOUT ->
              throw SoftDecoderException("Only 4:2:0 video is supported")
            else -> throw SoftDecoderException("Decode error ($st): ${NativeDecoder.nLastError(ctx)}")
          }
          if (isDraining) {
            idle = true
            return@synchronized
          }
          if (input == null) return@synchronized
          if (input.isEndOfStream) {
            NativeDecoder.nDrain(ctx)
            consumeInput(input, generation) { draining = true }
            return@synchronized
          }
          if (input.isFirstSample) firstSampleTimes.add(input.timeUs)
          val data = input.data!!
          when (val st = NativeDecoder.nSend(ctx, data, data.position(), data.remaining(), input.timeUs)) {
            NativeDecoder.OK -> consumeInput(input, generation) {}
            NativeDecoder.AGAIN -> idle = true
            else -> throw SoftDecoderException("Send error ($st): ${NativeDecoder.nLastError(ctx)}")
          }
        }
      } catch (e: SoftDecoderException) {
        synchronized(lock) { exception = e }
        notifyOutputAvailable()
      } catch (t: Throwable) {
        synchronized(lock) { exception = SoftDecoderException("Unexpected decoder error", t) }
        notifyOutputAvailable()
      }
      if (!keepOut) {
        out.releaseNativePicture()
        synchronized(lock) {
          out.clear()
          availableOutputs.addLast(out)
        }
      }
      if (idle) { againSleeps++; Thread.sleep(1) }
    }
  }

  private inline fun consumeInput(input: DecoderInputBuffer, generation: Int, onConsumed: () -> Unit) {
    synchronized(lock) {
      if (generation != flushGeneration) return
      if (queuedInputs.firstOrNull() === input) queuedInputs.removeFirst()
      recycleInput(input)
      onConsumed()
    }
    notifyInputAvailable()
  }

  /** Returns true if [out] was handed to the renderer. */
  private fun publishFrame(out: HdrFrame, generation: Int): Boolean {
    val timeUs = ptsOut[0]
    out.init(timeUs, outputMode, null)
    out.width = meta[NativeDecoder.META_WIDTH]
    out.height = meta[NativeDecoder.META_HEIGHT]
    val hints = colorHints
    out.bitDepth = meta[NativeDecoder.META_BIT_DEPTH]
    out.transfer = when (meta[NativeDecoder.META_TRANSFER]) {
      16 -> Transfer.PQ
      18 -> Transfer.HLG
      1, 6, 14, 15 -> Transfer.SDR
      else -> hints.transfer // VP9 bitstreams do not carry the transfer function
    }
    out.bt2020 = when (meta[NativeDecoder.META_PRIMARIES]) {
      9 -> true
      -1, 2 -> hints.bt2020 || meta[NativeDecoder.META_MATRIX] == 9 || meta[NativeDecoder.META_MATRIX] == 10
      else -> false
    }
    out.fullRange = meta[NativeDecoder.META_FULL_RANGE] != 0 || hints.fullRange
    out.hdrInfo = bitstreamHdrInfo() ?: hints.hdrInfo
    val start = outputStartTimeUs
    if (start != C.TIME_UNSET && timeUs < start) {
      synchronized(lock) { if (generation == flushGeneration) skippedOutputs++ }
      return false
    }
    synchronized(lock) {
      if (firstSampleTimes.remove(timeUs)) out.addFlag(C.BUFFER_FLAG_FIRST_SAMPLE)
    }
    return publish(out, generation) {}
  }

  private inline fun publish(out: HdrFrame, generation: Int, onPublished: () -> Unit): Boolean {
    synchronized(lock) {
      if (generation != flushGeneration || released) return false
      out.skippedOutputBufferCount = skippedOutputs
      skippedOutputs = 0
      queuedOutputs.addLast(out)
      onPublished()
    }
    notifyOutputAvailable()
    return true
  }

  private fun bitstreamHdrInfo(): HdrStaticInfo? {
    val m = meta
    if (m[NativeDecoder.META_HAS_MDCV] == 0) return null
    val c = { i: Int -> m[NativeDecoder.META_MDCV_RX + i] / 50000f }
    val hasCll = m[NativeDecoder.META_HAS_CLL] != 0
    return HdrStaticInfo(
      c(0), c(1), c(2), c(3), c(4), c(5), c(6), c(7),
      maxLuminance = m[NativeDecoder.META_MDCV_MAX_LUM] / 10000f,
      minLuminance = m[NativeDecoder.META_MDCV_MIN_LUM] / 10000f,
      maxCll = if (hasCll) m[NativeDecoder.META_MAX_CLL].toFloat() else 0f,
      maxFall = if (hasCll) m[NativeDecoder.META_MAX_FALL].toFloat() else 0f,
    )
  }
}
