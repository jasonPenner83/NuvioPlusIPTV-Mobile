package com.nuvio.app.car.cast

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * Tiny HTTP server for passengers on the same Wi-Fi as the Android Auto phone (for example the
 * aa-proxy-rs Pi's network, or the phone's hotspot). They open the address shown on the car
 * screen, paste a link, and it plays. No extra dependency: a ServerSocket and a static page.
 */
class CarCastWebServer(private val port: Int = DEFAULT_PORT) {
    private val log = Logger.withTag("NuvioCarCastWeb")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null

    fun start() {
        if (acceptJob?.isActive == true) return
        acceptJob = scope.launch {
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                server = socket
                log.i { "Passenger page on port $port: ${addresses()}" }
                while (isActive) {
                    val client = socket.accept()
                    launch { handle(client) }
                }
            } catch (error: Exception) {
                if (isActive) log.w(error) { "Passenger page server stopped" }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        acceptJob?.cancel()
        acceptJob = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    /** Addresses passengers can open, e.g. http://192.168.4.23:8765 */
    fun addresses(): List<String> = localIpv4Addresses().map { "http://$it:$port" }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = input.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]
            var contentLength = 0
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0 && line.substring(0, separator).trim().equals("Content-Length", true)) {
                    contentLength = line.substring(separator + 1).trim().toIntOrNull() ?: 0
                }
            }
            val body = if (contentLength in 1..MAX_BODY) {
                val bytes = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(bytes, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                String(bytes, 0, read, Charsets.UTF_8)
            } else {
                ""
            }
            val path = target.substringBefore('?')
            val out = socket.getOutputStream()
            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    respond(out, 200, "text/html; charset=utf-8", PAGE)
                method == "GET" && path == "/status" ->
                    respond(out, 200, "application/json", statusJson())
                method == "POST" && path == "/cast" -> {
                    val form = parseForm(body)
                    val link = form["url"].orEmpty()
                    val sender = form["name"]?.take(40)
                    val result = runBlocking { CarCastHub.submit(link, sender) }
                    val (code, message) = when (result) {
                        is CarCastHub.Result.Queued -> 200 to
                            if (result.carConnected) "Playing on the car screen." else "Queued for when the car connects."
                        is CarCastHub.Result.Rejected -> 400 to result.reason
                    }
                    respond(out, code, "application/json", """{"message":${message.jsonString()}}""")
                }
                method == "POST" && path == "/control" -> {
                    val command = when (parseForm(body)["cmd"]) {
                        "pause" -> CarCastCommand.TOGGLE_PAUSE
                        "stop" -> CarCastCommand.STOP
                        "back" -> CarCastCommand.BACK
                        "forward" -> CarCastCommand.FORWARD
                        else -> null
                    }
                    if (command == null) {
                        respond(out, 400, "application/json", """{"message":"Unknown command"}""")
                    } else {
                        CarCastHub.command(command)
                        respond(out, 200, "application/json", """{"message":"OK"}""")
                    }
                }
                else -> respond(out, 404, "text/plain", "Not found")
            }
        }
    }

    private fun statusJson(): String {
        val playing = CarCastHub.nowPlaying
        return """{"carConnected":${CarCastHub.carConnected},"nowPlaying":${playing?.jsonString() ?: "null"}}"""
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun BufferedInputStream.readLine(): String? {
        val buffer = StringBuilder()
        while (true) {
            val b = read()
            if (b < 0) return if (buffer.isEmpty()) null else buffer.toString()
            if (b == '\n'.code) return buffer.toString().trimEnd('\r')
            if (buffer.length > 8_192) return null
            buffer.append(b.toChar())
        }
    }

    private fun parseForm(body: String): Map<String, String> =
        body.split('&').mapNotNull { pair ->
            val key = pair.substringBefore('=', "")
            if (key.isEmpty()) return@mapNotNull null
            val value = pair.substringAfter('=', "")
            runCatching {
                URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
            }.getOrNull()
        }.toMap()

    private fun String.jsonString(): String = buildString {
        append('"')
        this@jsonString.forEach { c ->
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    companion object {
        const val DEFAULT_PORT = 8765
        private const val MAX_BODY = 16 * 1024

        fun localIpv4Addresses(): List<String> =
            runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }
                    .map { it.hostAddress.orEmpty() }
                    .filter { it.isNotBlank() }
                    .distinct()
            }.getOrDefault(emptyList())

        private val PAGE = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Nuvio Auto</title>
<style>
  :root { color-scheme: dark; }
  body { margin: 0; font-family: system-ui, sans-serif; background: #020404; color: #eef2f2; }
  main { max-width: 520px; margin: 0 auto; padding: 24px 16px; }
  h1 { font-size: 24px; margin: 0 0 4px; }
  p { color: #a9b3b3; margin: 0 0 16px; line-height: 1.4; }
  label { display: block; font-size: 14px; color: #a9b3b3; margin: 12px 0 6px; }
  input { width: 100%; box-sizing: border-box; padding: 14px; font-size: 16px; border-radius: 10px;
          border: 1px solid #2a3434; background: #0d1414; color: #eef2f2; }
  button { font-size: 16px; padding: 14px; border-radius: 10px; border: 0; cursor: pointer; }
  .primary { width: 100%; margin-top: 16px; background: #e8f3f1; color: #020404; font-weight: 600; }
  .row { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin-top: 8px; }
  .row button { background: #172121; color: #eef2f2; }
  #msg { min-height: 22px; margin-top: 12px; }
  #now { margin-top: 28px; padding-top: 16px; border-top: 1px solid #1d2727; }
</style>
</head>
<body>
<main>
  <h1>Play on the car screen</h1>
  <p>Paste a YouTube link or a direct video link (mp4, m3u8, mkv…). In YouTube, tap Share, then Copy link.</p>
  <form id="f">
    <label for="url">Link</label>
    <input id="url" name="url" type="url" inputmode="url" autocomplete="off" placeholder="https://youtu.be/…" required>
    <label for="name">Your name (optional)</label>
    <input id="name" name="name" type="text" maxlength="40" autocomplete="nickname">
    <button class="primary" type="submit">Play on car</button>
  </form>
  <div id="msg"></div>
  <section id="now">
    <p id="status">Checking the car…</p>
    <div class="row">
      <button data-cmd="back" aria-label="Back 15 seconds">-15s</button>
      <button data-cmd="pause" aria-label="Play or pause">⏯</button>
      <button data-cmd="forward" aria-label="Forward 30 seconds">+30s</button>
      <button data-cmd="stop" aria-label="Stop">Stop</button>
    </div>
  </section>
</main>
<script>
  const msg = document.getElementById('msg');
  const nameInput = document.getElementById('name');
  try { nameInput.value = localStorage.getItem('nuvio-name') || ''; } catch (e) {}
  document.getElementById('f').addEventListener('submit', async (e) => {
    e.preventDefault();
    try { localStorage.setItem('nuvio-name', nameInput.value); } catch (err) {}
    msg.textContent = 'Sending…';
    const body = new URLSearchParams(new FormData(e.target));
    try {
      const r = await fetch('/cast', { method: 'POST', body });
      const j = await r.json();
      msg.textContent = j.message;
      if (r.ok) document.getElementById('url').value = '';
    } catch (err) { msg.textContent = 'Could not reach the car phone.'; }
  });
  document.querySelectorAll('[data-cmd]').forEach((b) => b.addEventListener('click', () => {
    fetch('/control', { method: 'POST', body: new URLSearchParams({ cmd: b.dataset.cmd }) });
  }));
  async function poll() {
    try {
      const j = await (await fetch('/status')).json();
      document.getElementById('status').textContent = !j.carConnected
        ? 'Nuvio isn’t open on the car screen right now.'
        : (j.nowPlaying ? 'Now playing: ' + j.nowPlaying : 'Nothing playing.');
    } catch (e) { document.getElementById('status').textContent = 'Car phone not reachable.'; }
  }
  poll(); setInterval(poll, 5000);
</script>
</body>
</html>
""".trimIndent()
    }
}
