package com.dramaexpress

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
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * ShortTV's episodes on DramaExpress ("hls-enc") are HLS whose .ts pieces are scrambled, and the site's player
 * unscrambles them in the browser. A video player can't, so this small server on the device (127.0.0.1, a free
 * port) hands the player normal HLS: it fetches the playlist and pieces through the site's relay
 * (cdn.dramadizilerim.xyz/https/{host}/{path}, which answers only requests from the site) and unscrambles each piece.
 *
 * A scrambled piece: a 1024-byte header ("shortmax…"); its bytes 16–20 and 20–24 are, as decimal text, the offset of
 * the 16-character AES key within the header and the length of the encrypted part that follows the header.
 * That part is AES-128-CBC (iv "shortmax00000000", PKCS#7); the rest of the piece is plain. "hls-encrypted-full"
 * pieces are encrypted to the end.
 *
 *  - /p?u={relay playlist}: the playlist, its pieces (and variant playlists) pointing back here
 *  - /s?u={relay piece}: the piece, unscrambled
 *  - /m?u={DramaBox .encrypt.mp4}: the MP4, unscrambled (DramaBoxMp4), byte ranges honoured
 */
object ShortTvRelay {
    private const val RELAY = "https://cdn.dramadizilerim.xyz/"
    private const val SITE = "https://dramaexpress.net"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Volatile private var server: ServerSocket? = null

    /** The address to play [link] (a ShortTV HLS playlist) at, starting the server if it isn't running. */
    fun playUrl(link: String): String {
        val relayed = if (link.startsWith(RELAY)) link else Regex("""^(https?)://(.+)$""").replace(link) { "$RELAY${it.groupValues[1]}/${it.groupValues[2]}" }
        return "http://127.0.0.1:${port()}/p?u=${URLEncoder.encode(relayed, "UTF-8")}"
    }

    /** The address to play [link] (one of DramaBox's scrambled MP4 files) at. */
    fun mp4Url(link: String): String = "http://127.0.0.1:${port()}/m?u=${URLEncoder.encode(link, "UTF-8")}"

    @Synchronized
    private fun port(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread({
            while (!s.isClosed) {
                val socket = try { s.accept() } catch (_: Throwable) { break }
                Thread({ serve(socket) }, "ShortTvRelay-conn").apply { isDaemon = true }.start()
            }
        }, "ShortTvRelay").apply { isDaemon = true }.start()
        return s.localPort
    }

    private fun serve(socket: Socket) = socket.use { sock ->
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
            val path = target.substringBefore('?')
            val u = target.substringAfter("u=", "").substringBefore('&').let { URLDecoder.decode(it, "UTF-8") }
            val out = sock.getOutputStream()
            if (path == "/m" && DramaBoxMp4.master(u) != null) return@use DramaBoxMp4.serve(out, u, range, method)
            if (!u.startsWith(RELAY)) return@use respond(out, 404, "text/plain", "not found".toByteArray(), method)
            when (path) {
                "/p" -> respond(out, 200, "application/vnd.apple.mpegurl", playlist(u).toByteArray(), method)
                "/s" -> respond(out, 200, "video/mp2t", piece(u), method)
                else -> respond(out, 404, "text/plain", "not found".toByteArray(), method)
            }
        } catch (_: Throwable) {
            runCatching { respond(sock.getOutputStream(), 502, "text/plain", "relay failed".toByteArray(), "GET") }
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray, method: String) {
        val status = when (code) { 200 -> "OK"; 404 -> "Not Found"; else -> "Bad Gateway" }
        out.write(
            ("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
        )
        if (method != "HEAD") out.write(body)
        out.flush()
    }

    private fun fetch(url: String): ByteArray {
        val req = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT).header("Origin", SITE).header("Referer", "$SITE/")
            .build()
        app.baseClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("relay answered ${res.code}")
            return res.body?.bytes() ?: ByteArray(0)
        }
    }

    /** The playlist with every piece and variant playlist made absolute, through the relay, and pointing here. */
    private fun playlist(url: String): String {
        val base = java.net.URI(url)
        val text = String(fetch(url), Charsets.UTF_8)
        val self = "http://127.0.0.1:${port()}"
        return text.lines().joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> Regex("""URI="([^"]+)"""").replace(line) { m ->
                    val abs = relay(base.resolve(m.groupValues[1]).toString())
                    "URI=\"$self/${if (".m3u8" in abs) "p" else "s"}?u=${URLEncoder.encode(abs, "UTF-8")}\""
                }
                else -> {
                    val abs = relay(base.resolve(t).toString())
                    "$self/${if (".m3u8" in abs.substringBefore('?')) "p" else "s"}?u=${URLEncoder.encode(abs, "UTF-8")}"
                }
            }
        }
    }

    private fun relay(abs: String): String =
        if (abs.startsWith(RELAY)) abs else Regex("""^(https?)://(.+)$""").replace(abs) { "$RELAY${it.groupValues[1]}/${it.groupValues[2]}" }

    /** A piece, unscrambled when it is one of ShortTV's scrambled .ts pieces. */
    private fun piece(url: String): ByteArray {
        val data = fetch(url)
        val path = url.substringBefore('?')
        if ("hls-encrypted" !in path || !path.endsWith(".ts")) return data
        return unscramble(data, full = "hls-encrypted-full" in path)
    }

    fun unscramble(n: ByteArray, full: Boolean): ByteArray {
        if (n.size < 1040 || String(n, 0, 8, Charsets.ISO_8859_1) != "shortmax") return n
        val offset = String(n, 16, 4, Charsets.UTF_8).trim().toInt()
        val length = String(n, 20, 4, Charsets.UTF_8).trim().toInt()
        val key = String(n, 0, 1024, Charsets.UTF_8).substring(offset, offset + 16).toByteArray(Charsets.UTF_8)
        require(key.size == 16) { "bad key" }
        val end = if (full) n.size else 1024 + length
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec("shortmax00000000".toByteArray(Charsets.ISO_8859_1)))
        val plain = cipher.doFinal(n, 1024, end - 1024)
        val rest = n.size - end
        val out = ByteArray(plain.size + rest)
        System.arraycopy(plain, 0, out, 0, plain.size)
        System.arraycopy(n, end, out, plain.size, rest)
        return out
    }
}
