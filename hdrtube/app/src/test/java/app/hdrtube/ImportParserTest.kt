package app.hdrtube

import app.hdrtube.library.ChannelRss
import app.hdrtube.library.ImportBatch
import app.hdrtube.library.ImportParser
import app.hdrtube.library.ImportServer
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportParserTest {
  private val a = "UCBJycsmduvYEL83R_U4JriQ"
  private val b = "UCXuqSBlHAE6Xw-yeJA0Tunw"

  @Test
  fun takeoutSubscriptions() {
    val csv = "\uFEFFChannel Id,Channel Url,Channel Title\r\n" +
      "$a,http://www.youtube.com/channel/$a,Marques Brownlee\r\n" +
      "$b,http://www.youtube.com/channel/$b,\"Linus, \"\"Tech\"\" Tips\"\r\n\r\n"
    val r = ImportParser.parseFile("Takeout/YouTube and YouTube Music/subscriptions/subscriptions.csv", csv)
    assertEquals(listOf(a, b), r.channels.map { it.id })
    assertEquals("Linus, \"Tech\" Tips", r.channels[1].title)
    assertTrue(r.playlists.isEmpty())
  }

  @Test
  fun takeoutPlaylistCurrentLayout() {
    val csv = "Video ID,Playlist Video Creation Timestamp\n" +
      "dQw4w9WgXcQ,2024-01-01T00:00:00+00:00\n_XFZo1lyKDg,2024-01-02T00:00:00+00:00\n"
    val r = ImportParser.parseFile("Takeout/YouTube and YouTube Music/playlists/Watch later-videos.csv", csv)
    assertEquals(1, r.playlists.size)
    assertEquals("Watch later", r.playlists[0].title)
    assertEquals(listOf("dQw4w9WgXcQ", "_XFZo1lyKDg"), r.playlists[0].videoIds)
    assertTrue(r.channels.isEmpty())
  }

  @Test
  fun takeoutPlaylistOlderLayout() {
    val csv = "Playlist Id,Channel Id,Time Created,Time Updated,Title,Description,Visibility\n" +
      "PLabcdefghijklmnop,$a,2020-01-01,2020-01-02,HDR demos,,Private\n\n" +
      "Video Id,Time Added\n" +
      "dQw4w9WgXcQ,2020-01-01 00:00:00 UTC\n"
    val r = ImportParser.parseFile("playlists/HDR demos.csv", csv)
    assertEquals("HDR demos", r.playlists.single().title)
    assertEquals(listOf("dQw4w9WgXcQ"), r.playlists.single().videoIds)
    assertTrue("metadata block's Channel Id is not a subscription", r.channels.isEmpty())
  }

  @Test
  fun newPipeExport() {
    val json = """{"app_version":"0.27.0","app_version_int":1000,"subscriptions":[
      {"service_id":0,"url":"https://www.youtube.com/channel/$a","name":"MKBHD"},
      {"service_id":1,"url":"https://soundcloud.com/someone","name":"Not YouTube"},
      {"service_id":0,"url":"https://www.youtube.com/@LinusTechTips","name":"LTT"}]}"""
    val r = ImportParser.parseFile("newpipe_subscriptions.json", json)
    assertEquals(listOf(a), r.channels.map { it.id })
    assertEquals(listOf("https://www.youtube.com/@LinusTechTips"), r.channelUrls)
  }

  @Test
  fun freeTubeExport() {
    val db = """{"name":"All Channels","bgColor":"#000","subscriptions":[{"id":"$a","name":"MKBHD","thumbnail":"x"}],"_id":"allChannels"}
{"name":"Tech","subscriptions":[{"id":"$b","name":"LTT"}],"_id":"x1"}"""
    val r = ImportParser.parseFile("freetube-subscriptions.db", db)
    assertEquals(setOf(a, b), r.channels.map { it.id }.toSet())
  }

  @Test
  fun pastedLinks() {
    val text = """
      https://www.youtube.com/@mkbhd
      @LinusTechTips
      https://www.youtube.com/channel/$a
      https://youtube.com/playlist?list=PLx0sYbCqOb8TBPRdmBHs5Iftvv9TPboYG
      https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=WL
      https://www.youtube.com/watch?v=dQw4w9WgXcQ
    """
    val r = ImportParser.parseLinks(text)
    assertEquals(listOf(a), r.channels.map { it.id })
    assertEquals(listOf("https://www.youtube.com/@mkbhd", "https://www.youtube.com/@LinusTechTips"), r.channelUrls)
    assertEquals(listOf("PLx0sYbCqOb8TBPRdmBHs5Iftvv9TPboYG"), r.playlistIds)
  }

  @Test
  fun channelFeedMarksShorts() {
    val xml = """<feed><title>Linus Tech Tips</title>
      <entry><yt:videoId>8aDW-BJerdg</yt:videoId><yt:channelId>$b</yt:channelId><title>A short &amp; sweet</title>
       <link rel="alternate" href="https://www.youtube.com/shorts/8aDW-BJerdg"/>
       <author><name>Linus Tech Tips</name></author><published>2026-12-17T23:36:22+00:00</published>
       <media:thumbnail url="https://i1.ytimg.com/vi/8aDW-BJerdg/hqdefault.jpg" width="480" height="360"/>
       <media:statistics views="785506"/></entry>
      <entry><yt:videoId>DV5aTW8ExF4</yt:videoId><yt:channelId>$b</yt:channelId><title>Upgrade</title>
       <link rel="alternate" href="https://www.youtube.com/watch?v=DV5aTW8ExF4"/>
       <author><name>Linus Tech Tips</name></author><published>2026-12-17T18:06:51+00:00</published></entry>
      </feed>"""
    val f = ChannelRss.parse(xml)
    assertEquals("Linus Tech Tips", f.channelTitle)
    assertEquals(listOf(true, false), f.entries.map { it.isShort })
    assertEquals("A short & sweet", f.entries[0].item.title)
    assertEquals(785506L, f.entries[0].item.views)
    assertEquals("https://www.youtube.com/channel/$b", f.entries[1].item.channelUrl)
  }

  @Test
  fun serverAcceptsUploadsOnlyWithCode() {
    var got: ImportBatch? = null
    val server = ImportServer("<html>page</html>") { got = it; "ok ${it.channels.size}" }
    server.start()
    try {
      val base = "http://127.0.0.1:${server.port}"
      val page = URL("$base/${server.code}").openConnection() as HttpURLConnection
      assertEquals(200, page.responseCode)
      assertEquals("<html>page</html>", page.inputStream.readBytes().toString(Charsets.UTF_8))
      assertEquals(404, (URL("$base/nope").openConnection() as HttpURLConnection).responseCode)

      val body = """{"files":[{"name":"subscriptions.csv","text":"Channel Id,Channel Url,Channel Title\n$a,x,MKBHD\n"}],"links":"@LinusTechTips"}"""
      val post = URL("$base/${server.code}/import").openConnection() as HttpURLConnection
      post.requestMethod = "POST"
      post.doOutput = true
      post.setRequestProperty("Content-Type", "application/json")
      post.outputStream.use { it.write(body.toByteArray()) }
      assertEquals(200, post.responseCode)
      assertEquals("""{"message":"ok 1"}""", post.inputStream.readBytes().toString(Charsets.UTF_8))
      assertEquals(listOf(a), got!!.channels.map { it.id })
      assertEquals(listOf("https://www.youtube.com/@LinusTechTips"), got!!.channelUrls)
    } finally {
      server.stop()
    }
  }
}
