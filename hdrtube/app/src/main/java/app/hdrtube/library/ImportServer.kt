package app.hdrtube.library

import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * A tiny web server on the local network, open only while the import screen
 * is showing, so a phone or computer can send files to the TV. The page lives
 * at http://<tv>:<port>/<code>; anything without the random code gets a 404.
 *
 * The upload page unzips and reads files in the browser and posts JSON:
 * {"files":[{"name":…,"text":…}],"links":"…"}. [onImport] runs on the
 * connection's thread and its answer is shown on the phone.
 */
class ImportServer(
  private val page: String,
  private val onImport: (ImportBatch) -> String,
) {
  /** Same for the whole app run, so a page already open on a phone keeps working. */
  val code: String get() = sessionCode
  private var socket: ServerSocket? = null

  val port get() = socket?.localPort ?: 0

  /** e.g. http://192.168.1.20:8765/k7q2, or null before start or with no network. */
  val url: String?
    get() = lanAddress()?.let { "http://${it.hostAddress}:$port/$code" }

  fun start() {
    if (socket != null) return
    val s = runCatching { ServerSocket(PORT) }.getOrElse { ServerSocket(0) }
    socket = s
    thread(name = "import-server", isDaemon = true) {
      while (!s.isClosed) {
        val c = runCatching { s.accept() }.getOrNull() ?: break
        thread(name = "import-conn", isDaemon = true) { c.use { serve(it) } }
      }
    }
  }

  fun stop() {
    runCatching { socket?.close() }
    socket = null
  }

  private fun serve(c: Socket) {
    c.soTimeout = 60_000
    val input = c.getInputStream()
    val head = readHead(input) ?: return
    val lines = head.split("\r\n")
    val (method, path) = lines.first().split(" ").let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
    val headers = lines.drop(1).mapNotNull { l ->
      l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() }
    }.toMap()
    val out = c.getOutputStream()
    fun respond(status: String, type: String, body: String) {
      val bytes = body.toByteArray()
      out.write(("HTTP/1.1 $status\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
        "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
      out.write(bytes)
      out.flush()
    }
    val base = "/$code"
    when {
      method == "GET" && (path == base || path == "$base/") -> respond("200 OK", "text/html", page)
      method == "POST" && path == "$base/import" -> {
        val length = headers["content-length"]?.toLongOrNull() ?: -1
        if (length < 0 || length > MAX_BODY) {
          respond("413 Payload Too Large", "application/json", message("That upload is too big. Export only subscriptions and playlists from Takeout."))
          return
        }
        val body = readBody(input, length.toInt())
        val answer = runCatching { onImport(parseRequest(body)) }
          .getOrElse { "Import failed: ${it.message ?: it.javaClass.simpleName}" }
        respond("200 OK", "application/json", message(answer))
      }
      else -> respond("404 Not Found", "text/plain", "Not found. Use the address shown on the TV.")
    }
  }

  private fun message(s: String) = JsonWriter.string(JsonObject().apply { put("message", s) })

  private fun parseRequest(body: String): ImportBatch {
    val json = JsonParser.`object`().from(body)
    var batch = ImportBatch()
    val files = json.getArray("files")
    if (files != null) for (i in 0 until files.size) {
      val f = files.getObject(i) ?: continue
      batch += ImportParser.parseFile(f.getString("name", ""), f.getString("text", ""))
    }
    json.getString("links")?.takeIf { it.isNotBlank() }?.let { batch += ImportParser.parseLinks(it) }
    return batch
  }

  private fun readHead(input: InputStream): String? {
    val buf = ByteArrayOutputStream()
    var state = 0 // matched bytes of \r\n\r\n
    while (buf.size() < 16_384) {
      val b = input.read()
      if (b < 0) return null
      buf.write(b)
      state = when {
        b == '\r'.code && (state == 0 || state == 2) -> state + 1
        b == '\n'.code && (state == 1 || state == 3) -> state + 1
        b == '\r'.code -> 1
        else -> 0
      }
      if (state == 4) return buf.toString(Charsets.ISO_8859_1.name()).trimEnd()
    }
    return null
  }

  private fun readBody(input: InputStream, length: Int): String {
    val bytes = ByteArray(length)
    var n = 0
    while (n < length) {
      val r = input.read(bytes, n, length - n)
      if (r < 0) break
      n += r
    }
    return String(bytes, 0, n, Charsets.UTF_8)
  }

  companion object {
    const val PORT = 8765
    private const val MAX_BODY = 48L shl 20
    private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
    private val random = SecureRandom()
    private val sessionCode: String by lazy { (1..4).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("") }

    /** The TV's address on the home network (Wi-Fi or Ethernet). */
    fun lanAddress(): InetAddress? = runCatching {
      NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .sortedByDescending { it.isSiteLocalAddress }
        .firstOrNull()
    }.getOrNull()
  }
}
