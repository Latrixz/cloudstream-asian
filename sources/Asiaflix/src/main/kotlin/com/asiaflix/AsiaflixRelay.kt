package com.asiaflix

import com.lagradost.cloudstream3.app
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The site's proxy for whole files (hlsproxy-….asiaflix.in/mp4-proxy, used for Mixdrop) answers 500 unless a part of
 * the file is asked for (a Range), and a phone's player asks for none when it starts at the beginning. The file
 * itself only opens for that proxy. So the player is given this small server on the device (127.0.0.1, a free port)
 * instead: it passes each request on with the player's Range, or "bytes=0-" when the player gave none, and hands the
 * answer back as a plain whole file in that case.
 *
 *  - /r?u={proxy address}
 */
object AsiaflixRelay {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Volatile private var server: ServerSocket? = null

    /** Whether [link] is the site's whole-file proxy, which needs this server. */
    fun needed(link: String): Boolean =
        Regex("""^https://[^/]*\.asiaflix\.in/mp4-proxy\?""").containsMatchIn(link)

    /** The address to play [link] at, starting the server if it isn't running. */
    fun playUrl(link: String): String = "http://127.0.0.1:${port()}/r?u=${URLEncoder.encode(link, "UTF-8")}"

    @Synchronized
    private fun port(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread({
            while (!s.isClosed) {
                val socket = try { s.accept() } catch (_: Throwable) { break }
                Thread({ serve(socket) }, "AsiaflixRelay-conn").apply { isDaemon = true }.start()
            }
        }, "AsiaflixRelay").apply { isDaemon = true }.start()
        return s.localPort
    }

    private fun serve(socket: Socket) = socket.use { sock ->
        val out = sock.getOutputStream()
        try {
            sock.soTimeout = 60_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return@use
            var range: String? = null
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("range:", ignoreCase = true)) range = h.substringAfter(':').trim()
            }
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0) ?: "GET"
            val target = parts.getOrNull(1) ?: "/"
            val u = target.substringAfter("u=", "").substringBefore('&').let { URLDecoder.decode(it, "UTF-8") }
            if (target.substringBefore('?') != "/r" || !needed(u)) return@use head(out, "404 Not Found", emptyList(), 0)
            val req = Request.Builder().url(u)
                .header("User-Agent", USER_AGENT).header("Referer", "https://asiaflix.net/")
                .header("Range", range ?: "bytes=0-")
                .build()
            app.baseClient.newCall(req).execute().use { res ->
                val body = res.body
                if (body == null || (res.code != 200 && res.code != 206)) return@use head(out, "502 Bad Gateway", emptyList(), 0)
                val type = res.header("Content-Type") ?: "video/mp4"
                val length = body.contentLength()
                val fields = mutableListOf("Content-Type: $type", "Accept-Ranges: bytes")
                // Asked for no part: the whole file, as a plain answer.
                val partial = range != null && res.code == 206
                if (partial) res.header("Content-Range")?.let { fields += "Content-Range: $it" }
                head(out, if (partial) "206 Partial Content" else "200 OK", fields, length)
                if (method != "HEAD") {
                    val input = body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.flush()
            }
        } catch (_: Throwable) {
            // The player went away, or the proxy failed mid-file: the connection just ends.
        }
    }

    private fun head(out: OutputStream, status: String, fields: List<String>, length: Long) {
        val sb = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        for (f in fields) sb.append(f).append("\r\n")
        if (length >= 0) sb.append("Content-Length: ").append(length).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }
}
