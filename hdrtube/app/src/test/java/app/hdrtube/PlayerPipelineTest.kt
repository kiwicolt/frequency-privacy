package app.hdrtube

import android.net.Uri
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.video.VideoDecoderOutputBufferRenderer
import androidx.test.core.app.ApplicationProvider
import app.hdrtube.decoder.DecoderConfig
import app.hdrtube.decoder.HdrFrame
import app.hdrtube.decoder.HdrVideoRenderer
import app.hdrtube.decoder.Transfer
import app.hdrtube.net.NewPipeDownloader
import app.hdrtube.yt.AdaptiveFormat
import app.hdrtube.yt.DashManifest
import app.hdrtube.yt.YouTube
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.schabi.newpipe.extractor.NewPipe
import java.io.File
import java.util.Collections

/**
 * End-to-end: app DASH manifest -> Media3 DASH/WebM/MP4 -> HdrVideoRenderer ->
 * SoftHdrDecoder -> output buffers, using the start of a real YouTube HDR
 * video downloaded by YouTubeLiveTest.mediaDownloadWorks (files itagNNN.bin).
 *   -Dhdrtube.live=true -Dhdrtube.outdir=DIR -Dhdrtube.hostlib=libsoftdec.so
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class PlayerPipelineTest {
  private class Collector : VideoDecoderOutputBufferRenderer {
    val frames: MutableList<HdrFrameInfo> = Collections.synchronizedList(ArrayList())
    override fun setOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
      val f = outputBuffer as HdrFrame
      frames.add(HdrFrameInfo(f.timeUs, f.width, f.height, f.transfer, f.hdrInfo?.maxLuminance, f.hdrInfo?.maxCll))
      outputBuffer.release()
    }
  }

  data class HdrFrameInfo(val timeUs: Long, val w: Int, val h: Int, val transfer: Transfer, val maxLum: Float?, val maxCll: Float?)

  private fun play(itag: Int) {
    val dir = System.getProperty("hdrtube.outdir")
    val lib = System.getProperty("hdrtube.hostlib")
    assumeTrue(System.getProperty("hdrtube.live") == "true" && dir != null && lib != null)
    System.load(lib!!)
    val file = File(dir!!, "itag$itag.bin")
    // Offline mode: -Dhdrtube.ranges.NNN=initEnd,indexStart,indexEnd avoids calling YouTube.
    val ranges = System.getProperty("hdrtube.ranges.$itag")?.split(',')?.map { it.toLong() }
    val f = if (ranges != null) {
      AdaptiveFormat(itag, Uri.fromFile(file).toString(), "video/webm", "vp09.02.51.10.01.09.16.09.00",
        7_500_000, 1920, 1080, 60, 0, ranges[0], ranges[1], ranges[2], file.length(), 314_000,
        true, 0, 0, true, null, false, 16)
    } else {
      NewPipe.init(NewPipeDownloader())
      YouTube.details("LXb3EKWsInQ").formats.first { it.itag == itag }.copy(url = Uri.fromFile(file).toString())
    }
    val mpd = DashManifest.build(listOf(f), emptyList(), 314)
    val manifest = DashManifestParser().parse(Uri.parse("https://www.youtube.com/"), mpd.byteInputStream())

    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    var renderer: HdrVideoRenderer? = null
    val factory = RenderersFactory { handler, videoListener, _, _, _ ->
      arrayOf<Renderer>(HdrVideoRenderer(DecoderConfig(threads = 4), handler, videoListener).also { renderer = it })
    }
    val player = ExoPlayer.Builder(context, factory).build()
    val collector = Collector()
    player.setMediaSource(DashMediaSource.Factory(DefaultDataSource.Factory(context)).createMediaSource(manifest, MediaItem.fromUri("https://www.youtube.com/watch?v=x")))
    player.prepare()
    player.createMessage(renderer!!).setType(Renderer.MSG_SET_VIDEO_OUTPUT).setPayload(collector).send()
    player.play()
    var error: Exception? = null
    player.addListener(object : Player.Listener {
      override fun onPlayerError(e: androidx.media3.common.PlaybackException) { error = e }
    })
    val deadline = System.currentTimeMillis() + 60_000
    while (collector.frames.size < 120 && error == null && System.currentTimeMillis() < deadline) {
      shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
      Thread.sleep(20)
    }
    val fmt = player.videoFormat
    println("itag $itag: format ${fmt?.sampleMimeType} ${fmt?.codecs} ${fmt?.width}x${fmt?.height} colorInfo=${fmt?.colorInfo}")
    println("itag $itag: decoder ${renderer!!.decoderName}, ${collector.frames.size} frames rendered, error=$error")
    generateSequence(error as Throwable?) { it.cause }.forEach { println("  cause: $it") }
    println("itag $itag: first ${collector.frames.firstOrNull()}  last ${collector.frames.lastOrNull()}")
    player.release()
    assertTrue("playback error: $error", error == null)
    assertTrue("too few frames", collector.frames.size >= 120)
    val times = collector.frames.map { it.timeUs }
    assertEquals(times.sorted(), times)
    assertTrue(collector.frames.all { it.transfer == Transfer.PQ && it.w == 1920 && it.h == 1080 })
    assertTrue("HDR metadata", collector.frames.all { it.maxLum != null && it.maxLum > 0 })
  }

  @Test fun vp9HdrDash() = play(335)
  @Test fun av1HdrDash() = play(699)
}
