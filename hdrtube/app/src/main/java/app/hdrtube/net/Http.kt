package app.hdrtube.net

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object Http {
  /** Desktop browser UA for InnerTube/web requests (NewPipe's own default). */
  const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

  val client: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(30, TimeUnit.SECONDS)
      .addInterceptor(GoogleVideoInterceptor())
      .build()
  }
}

/**
 * Makes media requests to googlevideo.com look like YouTube's own players:
 * the byte range goes in a `range=` query parameter, requests are numbered
 * with `rn=`, they are POSTs with the body "x\0", and the User-Agent matches
 * the InnerTube client the URLs were issued to (visionOS). Without this,
 * YouTube throttles or rejects the streams.
 */
class GoogleVideoInterceptor : Interceptor {
  private val requestNumber = AtomicLong(0)

  override fun intercept(chain: Interceptor.Chain): Response {
    val req = chain.request()
    val url = req.url
    if (!url.host.endsWith("googlevideo.com") || !url.encodedPath.startsWith("/videoplayback")) {
      return chain.proceed(req)
    }
    val range = req.header("Range")?.removePrefix("bytes=")
    val b = url.newBuilder()
    if (url.queryParameter("rn") == null) b.addQueryParameter("rn", requestNumber.incrementAndGet().toString())
    if (range != null && url.queryParameter("range") == null) b.addQueryParameter("range", range)
    // Streams come from the visionOS client, so googlevideo expects its UA.
    val ua = YoutubeParsingHelper.getVisionOsUserAgent(null)
    val newReq: Request = req.newBuilder()
      .url(b.build())
      .removeHeader("Range")
      .header("User-Agent", ua)
      .post(byteArrayOf(0x78, 0).toRequestBody(null))
      .build()
    val resp = chain.proceed(newReq)
    // The range parameter yields "200 OK" with just the requested bytes; tell
    // the player it is a partial response so it does not skip ahead again.
    if (range != null && resp.code == 200) {
      val start = range.substringBefore('-')
      val end = range.substringAfter('-', "")
      val len = resp.body?.contentLength() ?: -1
      val endByte = when {
        end.isNotEmpty() -> end
        len >= 0 -> (start.toLong() + len - 1).toString()
        else -> ""
      }
      return resp.newBuilder().code(206).message("Partial Content")
        .header("Content-Range", "bytes $start-$endByte/*").build()
    }
    return resp
  }
}
