package app.hdrtube.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import app.hdrtube.net.Http
import okhttp3.Request
import java.util.concurrent.Executors

/** Minimal thumbnail loader with a memory cache. */
object ImageLoader {
  private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
  }
  private val pool = Executors.newFixedThreadPool(4)
  private val main = Handler(Looper.getMainLooper())

  fun load(view: ImageView, url: String?) {
    view.tag = url
    view.setImageDrawable(null)
    if (url == null) return
    cache.get(url)?.let { view.setImageBitmap(it); return }
    pool.execute {
      val bmp = try {
        Http.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
          val bytes = r.body?.bytes() ?: return@use null
          val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
          var sample = 1
          while (opts.outWidth / (sample * 2) >= 480) sample *= 2
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
      } catch (e: Exception) {
        null
      } ?: return@execute
      cache.put(url, bmp)
      main.post { if (view.tag == url) view.setImageBitmap(bmp) }
    }
  }
}
