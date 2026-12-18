package app.hdrtube

import app.hdrtube.net.NewPipeDownloader
import app.hdrtube.player.StreamSelector
import app.hdrtube.util.CodecPreference
import app.hdrtube.yt.DashManifest
import app.hdrtube.yt.YouTube
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.schabi.newpipe.extractor.NewPipe
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Talks to the real YouTube. Off by default; run with
 *   ./gradlew testDebugUnitTest -Dhdrtube.live=true --tests '*YouTubeLiveTest*'
 */
class YouTubeLiveTest {
  private fun setup() {
    assumeTrue(System.getProperty("hdrtube.live") == "true")
    // Same locale mapping as the app; -Dhdrtube.locale=en-NZ reproduces a device in NZ.
    val l = java.util.Locale.forLanguageTag(System.getProperty("hdrtube.locale") ?: "en-US")
    NewPipe.init(NewPipeDownloader(), app.hdrtube.App.youTubeLocalization(l), app.hdrtube.App.youTubeCountry(l))
  }

  @Test
  fun hdrFormatsAreExtracted() {
    setup()
    val id = System.getProperty("hdrtube.video") ?: "LXb3EKWsInQ"
    val d = YouTube.details(id)
    println("Title: ${d.title} (${d.durationSec}s) live=${d.isLive}")
    for (f in d.formats.sortedWith(compareBy({ it.mimeType }, { it.height }))) {
      println(String.format("  itag %3d %-10s %-36s %4dx%-4d %2dfps %6dkbps hdr=%-5s trc=%d drc=%s",
        f.itag, f.mimeType, f.codecs, f.width, f.height, f.fps, f.bitrate / 1000, f.isHdr, f.transfer, f.isDrc))
    }
    println("HDR video formats: ${d.hdrVideo.size}")
    for (pref in CodecPreference.values()) {
      val sel = StreamSelector.select(d, 1080, pref)
      println("$pref -> ${sel?.reason}: ${sel?.video?.map { it.itag }} audio=${sel?.audio?.itag}")
    }
    val sel = StreamSelector.select(d, 1080, CodecPreference.VP9_FIRST)!!
    val mpd = DashManifest.build(sel.video, listOfNotNull(sel.audio), d.durationSec)
    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(mpd.byteInputStream())
    println(mpd.lines().take(12).joinToString("\n") { it.take(200) })
    check(d.hdrVideo.isNotEmpty()) { "no HDR formats returned" }
  }

  /** Downloads the start of the 1080p HDR streams through the app's HTTP stack. */
  @Test
  fun mediaDownloadWorks() {
    setup()
    val out = System.getProperty("hdrtube.outdir") ?: return
    val d = YouTube.details(System.getProperty("hdrtube.video") ?: "LXb3EKWsInQ")
    for (itag in listOf(335, 699, 251)) {
      val f = d.formats.firstOrNull { it.itag == itag && !it.isDrc } ?: continue
      val file = java.io.File(out, "itag$itag.bin")
      file.outputStream().use { os ->
        var pos = 0L
        val chunk = 1_000_000L
        val total = minOf(f.contentLength, 6_000_000L)
        while (pos < total) {
          val end = minOf(pos + chunk, total) - 1
          val req = okhttp3.Request.Builder().url(f.url).header("Range", "bytes=$pos-$end").build()
          app.hdrtube.net.Http.client.newCall(req).execute().use { r ->
            val bytes = r.body!!.bytes()
            println("itag $itag range $pos-$end -> HTTP ${r.code} ${bytes.size} bytes, Content-Range=${r.header("Content-Range")}")
            check(r.code == 206) { "expected 206" }
            check(bytes.size.toLong() == end - pos + 1) { "short read" }
            os.write(bytes)
          }
          pos = end + 1
        }
      }
    }
  }

  @Test
  fun searchWorks() {
    setup()
    val page = YouTube.search("nature", hdrOnly = true)
    println("search results: ${page.items.size}")
    page.items.take(5).forEach { println("  ${it.id} ${it.title}") }
    check(page.items.isNotEmpty())
  }
}
