package app.hdrtube

import androidx.test.core.app.ApplicationProvider
import app.hdrtube.account.AccountException
import app.hdrtube.account.YouTubeAccount
import app.hdrtube.account.YouTubeApi
import app.hdrtube.library.ChannelRss
import com.grack.nanojson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountTest {
  private val live get() = System.getProperty("hdrtube.live") == "true"

  @Test
  fun videosListItemIsParsed() {
    val json = JsonParser.`object`().from("""
      {"id":"abc123","snippet":{"title":"Costa Rica &amp; more","channelTitle":"Jacob","liveBroadcastContent":"none",
        "thumbnails":{"high":{"url":"https://i.ytimg.com/vi/abc123/hqdefault.jpg"},"maxres":{"url":"https://i.ytimg.com/vi/abc123/maxresdefault.jpg"}}},
       "contentDetails":{"duration":"PT1H2M3S"},"statistics":{"viewCount":"12345"}}""")
    val v = YouTubeApi.toVideoItem(json)!!
    assertEquals("abc123", v.id)
    assertEquals(3723L, v.durationSec)
    assertEquals(12345L, v.views)
    assertEquals("https://i.ytimg.com/vi/abc123/maxresdefault.jpg", v.thumbnailUrl)
    val upcoming = JsonParser.`object`().from("""{"id":"x","snippet":{"liveBroadcastContent":"upcoming"}}""")
    assertNull(YouTubeApi.toVideoItem(upcoming))
  }

  @Test
  fun channelRssIsParsedLive() {
    assumeTrue(live)
    // Google for Developers
    val feed = ChannelRss.fetch("UC_x5XG1OV2P6uZZ5FSM9Ttw")
    val entries = feed.entries
    println("RSS ${feed.channelTitle}: ${entries.size}, newest ${entries.firstOrNull()}")
    assertTrue(entries.size >= 5)
    assertTrue(entries.all { it.item.id.length == 11 && it.publishedEpochSec > 1_100_000_000L })
  }

  @Test
  fun apiReportsBadTokenLive() {
    assumeTrue(live)
    val api = YouTubeApi({ "not-a-real-token" })
    val e = runCatching { api.myChannelTitle() }.exceptionOrNull()
    println("API error: ${e?.message}")
    assertTrue(e is AccountException)
    assertTrue(e!!.message!!.contains("401"))
  }

  @Test
  fun deviceFlowRejectsUnknownClientLive() {
    assumeTrue(live)
    val acct = YouTubeAccount(ApplicationProvider.getApplicationContext())
    acct.clientId = "1234567890-notarealclient.apps.googleusercontent.com"
    acct.clientSecret = "not-a-secret"
    val e = runCatching { acct.startSignIn() }.exceptionOrNull()
    println("Device flow error: ${e?.message}")
    assertTrue(e is AccountException)
    assertTrue(e!!.message!!.contains("client ID or secret"))
  }
}
