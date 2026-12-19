package app.hdrtube.ui

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.hdrtube.R
import app.hdrtube.library.ImportParser
import app.hdrtube.library.ImportServer
import app.hdrtube.library.Importer
import app.hdrtube.library.Library
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "My subscriptions": the channels and playlists kept on this device, and the
 * ways to add them without signing in. While this screen is open, a phone on
 * the same network can send a Google Takeout export or links to the TV
 * through [ImportServer].
 */
class LibraryActivity : ComponentActivity() {
  private lateinit var library: Library
  private lateinit var counts: TextView
  private lateinit var address: TextView
  private lateinit var qr: ImageView
  private lateinit var result: TextView
  private var server: ImportServer? = null

  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    library = Library.get(this)

    val col = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(48), dp(28), dp(48), dp(28))
    }
    col.addView(TextView(this).apply { text = "My subscriptions"; textSize = 26f; setTextColor(Color.WHITE) })
    counts = text("").apply { textSize = 18f }
    col.addView(counts)

    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    qr = ImageView(this).apply { setBackgroundColor(Color.WHITE) }
    row.addView(qr, LinearLayout.LayoutParams(dp(180), dp(180)).apply { setMargins(0, dp(16), dp(28), dp(16)) })
    val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    info.addView(text("Add them from your phone or computer").apply { textSize = 20f; setTextColor(Color.WHITE) })
    info.addView(text("Scan the code, or open this address in a browser on the same Wi-Fi:"))
    address = text("").apply { textSize = 22f; setTextColor(0xFF8AB4F8.toInt()) }
    info.addView(address)
    info.addView(text("Then upload your Google Takeout file (the page explains how to get it), a NewPipe or " +
      "FreeTube export, or paste channel links. No Google sign-in is needed."))
    row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    col.addView(row)

    result = text("").apply { setTextColor(0xFFA5D6A7.toInt()) }
    col.addView(result)

    val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    buttons.addView(button("Add a link on the TV") { promptLink() })
    buttons.addView(button("Channels") { manageChannels() })
    buttons.addView(button("Playlists") { managePlaylists() })
    buttons.addView(button("Remove everything") { confirmClear() })
    col.addView(buttons)

    setContentView(ScrollView(this).apply { addView(col) })
    // No screensaver while someone is getting files ready on their phone.
    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    refreshCounts()
    startServer()
  }

  override fun onStart() {
    super.onStart()
    refreshCounts()
  }

  // The server lives as long as this screen, not just while it's in front:
  // a screensaver or a notification must not cut off a phone mid-upload.
  private fun startServer() {
    val page = assets.open("import.html").use { it.readBytes().toString(Charsets.UTF_8) }
    val s = ImportServer(page) { batch ->
      runOnUiThread { result.text = "Receiving from your phone…" }
      val msg = Importer(library).apply(batch)
      runOnUiThread { result.text = msg; refreshCounts() }
      msg
    }
    s.start()
    server = s
    val url = s.url
    if (url == null) {
      address.text = "Not connected to a network."
      qr.setImageBitmap(null)
    } else {
      address.text = url
      qr.setImageBitmap(qrCode(url, dp(180)))
    }
  }

  override fun onDestroy() {
    server?.stop()
    server = null
    super.onDestroy()
  }

  private fun refreshCounts() {
    val c = library.channels().size
    val p = library.playlists().size
    counts.text = if (c == 0 && p == 0) "Nothing added yet."
    else "$c channel${if (c == 1) "" else "s"} · $p playlist${if (p == 1) "" else "s"} on this TV"
  }

  private fun promptLink() {
    val input = EditText(this).apply { hint = "@handle, channel link or playlist link"; isSingleLine = true }
    AlertDialog.Builder(this)
      .setTitle("Add a channel or playlist")
      .setView(input)
      .setPositiveButton("Add") { _, _ -> importText(input.text.toString()) }
      .setNegativeButton("Cancel", null)
      .show()
  }

  private fun importText(text: String) {
    val batch = ImportParser.parseLinks(text)
    result.text = "Looking it up…"
    lifecycleScope.launch {
      val msg = withContext(Dispatchers.IO) { Importer(library).apply(batch) }
      result.text = msg
      refreshCounts()
    }
  }

  private fun manageChannels() {
    val list = library.channels()
    if (list.isEmpty()) return toast("No channels yet.")
    AlertDialog.Builder(this)
      .setTitle("Channels (tap to remove)")
      .setItems(list.map { it.title.ifBlank { it.id } }.toTypedArray()) { _, i ->
        val ch = list[i]
        confirm("Remove ${ch.title.ifBlank { ch.id }}?") { library.removeChannel(ch.id); refreshCounts() }
      }
      .show()
  }

  private fun managePlaylists() {
    val list = library.playlists()
    if (list.isEmpty()) return toast("No playlists yet.")
    AlertDialog.Builder(this)
      .setTitle("Playlists (tap to remove)")
      .setItems(list.map { it.title }.toTypedArray()) { _, i ->
        val pl = list[i]
        confirm("Remove ${pl.title}?") { library.removePlaylist(pl.key); refreshCounts() }
      }
      .show()
  }

  private fun confirmClear() = confirm("Remove all channels and playlists from this TV?") {
    library.clear()
    result.text = ""
    refreshCounts()
  }

  private fun confirm(question: String, yes: () -> Unit) {
    AlertDialog.Builder(this)
      .setMessage(question)
      .setPositiveButton("Remove") { _, _ -> yes() }
      .setNegativeButton("Cancel", null)
      .show()
  }

  private fun qrCode(text: String, size: Int): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val px = IntArray(m.width * m.height) { i -> if (m[i % m.width, i / m.width]) Color.BLACK else Color.WHITE }
    return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
  }

  private fun text(s: String) = TextView(this).apply {
    text = s
    textSize = 16f
    setTextColor(0xCCFFFFFF.toInt())
    setPadding(0, dp(6), 0, dp(6))
  }

  private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    setTextColor(Color.WHITE)
    background = getDrawable(R.drawable.button_bg)
    setPadding(dp(18), 0, dp(18), 0)
    setOnClickListener { onClick() }
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
      setMargins(0, dp(12), dp(12), 0)
    }
  }

  private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
