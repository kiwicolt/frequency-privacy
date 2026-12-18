package app.hdrtube.decoder

import androidx.media3.common.C
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import java.util.concurrent.Executor

/** Decoder settings chosen by the user / the device benchmark. */
data class DecoderConfig(
  val threads: Int = Runtime.getRuntime().availableProcessors(),
  /** dav1d frame delay; 0 = dav1d default (frame threading on). */
  val av1MaxFrameDelay: Int = 0,
  val av1FilmGrain: Boolean = true,
  val inputBuffers: Int = 8,
  val outputBuffers: Int = 6,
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
  private val ctx: Long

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

  init {
    ctx = NativeDecoder.nOpen(codec, config.threads, config.av1MaxFrameDelay, config.av1FilmGrain)
    if (ctx == 0L) throw SoftDecoderException("Failed to open decoder: ${NativeDecoder.nOpenError()}")
    repeat(config.inputBuffers) {
      val b = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
      b.ensureSpaceForWrite(initialInputSize)
      availableInputs.addLast(b)
    }
    repeat(config.outputBuffers) {
      availableOutputs.addLast(HdrFrame { releaseOutputBuffer(it as HdrFrame) })
    }
    thread = Thread({ runLoop() }, "HdrTube:SoftDecoder").apply {
      priority = Thread.MAX_PRIORITY - 1
      start()
    }
  }

  override fun getName(): String =
    if (codec == NativeDecoder.CODEC_AV1) "dav1d-${NativeDecoder.nVersion(codec)}"
    else "ffvp9-${NativeDecoder.nVersion(codec)}"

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

  override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? = synchronized(lock) {
    exception?.let { throw it }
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
        while (!released && exception == null && !canWork()) lock.wait()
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
          when (val st = NativeDecoder.nReceive(ctx, out, meta, ptsOut)) {
            NativeDecoder.OK -> {
              decodedFrames++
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
        synchronized(lock) {
          out.clear()
          availableOutputs.addLast(out)
        }
      }
      if (idle) Thread.sleep(1)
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
