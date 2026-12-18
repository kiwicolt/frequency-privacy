package app.hdrtube.net

import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

/** NewPipeExtractor HTTP backend on OkHttp. */
class NewPipeDownloader : Downloader() {
  override fun execute(request: org.schabi.newpipe.extractor.downloader.Request): Response {
    val body = request.dataToSend()?.toRequestBody(null)
    val b = Request.Builder()
      .url(request.url())
      .method(request.httpMethod(), body)
      .header("User-Agent", Http.BROWSER_UA)
    for ((name, values) in request.headers()) {
      b.removeHeader(name)
      for (v in values) b.addHeader(name, v)
    }
    Http.client.newCall(b.build()).execute().use { resp ->
      if (resp.code == 429) {
        resp.close()
        throw ReCaptchaException("reCaptcha challenge requested", request.url())
      }
      val text = resp.body?.string()
      return Response(resp.code, resp.message, resp.headers.toMultimap(), text, resp.request.url.toString())
    }
  }
}
