package com.dramaexpress

import com.csasian.shared.CsBase64
import com.lagradost.cloudstream3.app
import okhttp3.Request
import java.io.OutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DramaBox's own ".encrypt.mp4" files: a normal MP4 whose samples (video frames, audio packets) are scrambled, each
 * sample's whole 16-byte blocks with AES-128 block by block (ECB); a sample's last few bytes and the rest of the file
 * are plain. The site's player unscrambles the file in the browser. ShortTvRelay's server (route /m) serves it to the
 * player unscrambled, a window at a time, so the player can seek with byte ranges as with any MP4.
 *
 * The sample key: the file's metadata (moov › udta › meta, key "AliyunPrivateKeyUri") holds a base64 text that opens
 * with AES-CBC (key and iv: the host's 16-character master) to JSON {ClientRand, ServerRand, PlainText}.
 * k1 = hex(md5(ClientRand))[8..24); ServerRand opens with k1 (iv k1) to s; k2 = hex(md5(ClientRand + s))[8..24);
 * PlainText opens with k2 (iv k1) to the base64 of the key.
 */
object DramaBoxMp4 {
    private val MASTERS = listOf(
        Regex("""(^|\.)dramaboxdb\.com$""", RegexOption.IGNORE_CASE) to "6eba09062155dcd2",
        Regex("""(^|\.)storeel\.app$""", RegexOption.IGNORE_CASE) to "d240c6a9a2d68888",
    )
    private const val RELAY = "https://cdn.dramadizilerim.xyz/?url="
    private const val SITE = "https://dramaexpress.net"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val WINDOW = 1 shl 20

    /** The host's master key when [link] is one of DramaBox's scrambled MP4 files, else null. */
    fun master(link: String): String? = runCatching {
        val uri = java.net.URI(link)
        val host = uri.host ?: return null
        val m = MASTERS.firstOrNull { it.first.containsMatchIn(host) } ?: return null
        if (Regex("""encrypt\.mp4$""", RegexOption.IGNORE_CASE).containsMatchIn(uri.path ?: "") || "etavirp_nuyila" in (uri.rawQuery ?: "")) m.second else null
    }.getOrNull()

    /** A file's layout: its size, the samples' byte ranges (by position) and their key (null: nothing to unscramble). */
    private class Layout(val size: Long, val key: ByteArray?, val starts: LongArray, val lens: IntArray, val viaRelay: Boolean)

    private val layouts = object : LinkedHashMap<String, Layout>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Layout>?) = size > 6
    }

    private fun layout(url: String): Layout {
        synchronized(layouts) { layouts[url] }?.let { return it }
        val l = read(url)
        synchronized(layouts) { layouts[url] = l }
        return l
    }

    // ------------------------------------------------------------------ fetching

    private class Part(val bytes: ByteArray, val total: Long)

    /** Bytes [from, to] of the file, directly or else through the site's relay. */
    private fun get(url: String, from: Long, to: Long, viaRelay: Boolean): Part {
        val address = if (viaRelay) RELAY + URLEncoder.encode(url, "UTF-8") else url
        val req = Request.Builder().url(address).header("User-Agent", USER_AGENT).header("Range", "bytes=$from-$to")
            .apply { if (viaRelay) header("Origin", SITE).header("Referer", "$SITE/") }
            .build()
        app.baseClient.newCall(req).execute().use { res ->
            val body = res.body ?: throw IllegalStateException("no body")
            when (res.code) {
                206 -> {
                    val total = res.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                    return Part(body.bytes(), total)
                }
                200 -> {
                    // The range was ignored: the whole file came.
                    val total = body.contentLength()
                    val input = body.byteStream()
                    var skip = from
                    while (skip > 0) { val n = input.skip(skip); if (n <= 0) break; skip -= n }
                    val want = (to - from + 1).toInt()
                    val out = ByteArray(want)
                    var got = 0
                    while (got < want) { val n = input.read(out, got, want - got); if (n < 0) break; got += n }
                    return Part(if (got == want) out else out.copyOf(got), total)
                }
                else -> throw IllegalStateException("answered ${res.code}")
            }
        }
    }

    // ------------------------------------------------------------------ reading the file's layout

    private fun read(url: String): Layout {
        var viaRelay = false
        val head = try { get(url, 0, 65535, false) } catch (_: Throwable) { viaRelay = true; get(url, 0, 65535, true) }
        val total = head.total
        var pos = 0L
        var moov: ByteArray? = null
        while (total < 0 || pos + 8 <= total) {
            val hdr = if (pos + 16 <= head.bytes.size) head.bytes.copyOfRange(pos.toInt(), pos.toInt() + 16) else get(url, pos, pos + 15, viaRelay).bytes
            if (hdr.size < 8) break
            var size = u32(hdr, 0)
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            if (size == 1L && hdr.size >= 16) size = u64(hdr, 8)
            if (size == 0L) size = if (total > 0) total - pos else break
            if (size < 8) break
            if (type == "moov") {
                moov = if (pos + size <= head.bytes.size) head.bytes.copyOfRange(pos.toInt(), (pos + size).toInt()) else get(url, pos, pos + size - 1, viaRelay).bytes
                break
            }
            pos += size
        }
        val m = moov ?: return Layout(total, null, LongArray(0), IntArray(0), viaRelay)
        val master = master(url)
        val key = master?.let { runCatching { sampleKey(m, it) }.getOrNull() }
        if (key == null) return Layout(total, null, LongArray(0), IntArray(0), viaRelay)
        val samples = samples(m).filter { it.second > 0 }.sortedBy { it.first }
        return Layout(total, key, LongArray(samples.size) { samples[it].first }, IntArray(samples.size) { samples[it].second }, viaRelay)
    }

    private fun u32(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 255) shl 24) or ((b[at + 1].toLong() and 255) shl 16) or ((b[at + 2].toLong() and 255) shl 8) or (b[at + 3].toLong() and 255)

    private fun u64(b: ByteArray, at: Int): Long = (u32(b, at) shl 32) or u32(b, at + 4)

    /** The child box [type] within b[from, to): its (start, end, data start), or null. */
    private fun box(b: ByteArray, from: Int, to: Int, type: String): IntArray? {
        var p = from
        while (p + 8 <= to) {
            val n = u32(b, p).toInt()
            if (n < 8) break
            if (String(b, p + 4, 4, Charsets.ISO_8859_1) == type) return intArrayOf(p, minOf(p + n, to), p + 8)
            p += n
        }
        return null
    }

    private fun find(b: ByteArray, s: String, from: Int, to: Int): Int {
        val x = s.toByteArray(Charsets.ISO_8859_1)
        var i = from
        while (i < to - 4) {
            if (b[i] == x[0] && b[i + 1] == x[1] && b[i + 2] == x[2] && b[i + 3] == x[3]) return i
            i++
        }
        return -1
    }

    /** Every sample's (file position, scrambled length: its size rounded down to whole 16-byte blocks). */
    private fun samples(m: ByteArray): List<Pair<Long, Int>> {
        val out = ArrayList<Pair<Long, Int>>()
        var p = 8
        while (p + 8 <= m.size) {
            val n = u32(m, p).toInt()
            if (n < 8) break
            val end = minOf(p + n, m.size)
            if (String(m, p + 4, 4, Charsets.ISO_8859_1) == "trak") {
                val mdia = box(m, p + 8, end, "mdia")
                val minf = mdia?.let { box(m, it[2], it[1], "minf") }
                val stbl = minf?.let { box(m, it[2], it[1], "stbl") }
                if (stbl != null) out += track(m, stbl[2], stbl[1])
            }
            p = end
        }
        return out
    }

    private fun track(m: ByteArray, from: Int, to: Int): List<Pair<Long, Int>> {
        val stsz = box(m, from, to, "stsz") ?: return emptyList()
        val stsc = box(m, from, to, "stsc") ?: return emptyList()
        val stco = box(m, from, to, "stco")
        val co64 = box(m, from, to, "co64")
        val fixed = u32(m, stsz[2] + 4).toInt()
        val count = u32(m, stsz[2] + 8).toInt()
        val sizes = IntArray(count) { if (fixed != 0) fixed else u32(m, stsz[2] + 12 + 4 * it).toInt() }
        val chunks: LongArray = when {
            stco != null -> LongArray(u32(m, stco[2] + 4).toInt()) { u32(m, stco[2] + 8 + 4 * it) }
            co64 != null -> LongArray(u32(m, co64[2] + 4).toInt()) { u64(m, co64[2] + 8 + 8 * it) }
            else -> return emptyList()
        }
        val runs = u32(m, stsc[2] + 4).toInt()
        val firsts = IntArray(runs) { u32(m, stsc[2] + 8 + 12 * it).toInt() }
        val pers = IntArray(runs) { u32(m, stsc[2] + 12 + 12 * it).toInt() }
        val out = ArrayList<Pair<Long, Int>>(count)
        var k = 0
        for (c in chunks.indices) {
            var per = 1
            var r = runs - 1
            while (r >= 0) { if (c + 1 >= firsts[r]) { per = pers[r]; break }; r-- }
            var at = chunks[c]
            var q = 0
            while (q < per && k < count) { out += at to (sizes[k] shr 4 shl 4); at += sizes[k]; k++; q++ }
        }
        return out
    }

    private fun sampleKey(m: ByteArray, master: String): ByteArray? {
        val k = find(m, "keys", 0, m.size)
        if (k < 4) return null
        val ks = k - 4
        if (u32(m, ks).let { it <= 20 || it >= 10000 }) return null
        val count = u32(m, ks + 12).toInt()
        val names = ArrayList<String>()
        var c = ks + 16
        repeat(count) {
            val n = u32(m, c).toInt()
            if (n < 8) return@repeat
            names += String(m, c + 8, n - 8, Charsets.UTF_8)
            c += n
        }
        val il = find(m, "ilst", ks, m.size) - 4
        if (il < 0) return null
        val ilEnd = il + u32(m, il).toInt()
        var d = il + 8
        var uri: String? = null
        while (d + 8 < ilEnd) {
            val n = u32(m, d).toInt()
            if (n < 8) break
            val idx = u32(m, d + 4).toInt()
            val len = u32(m, d + 8).toInt()
            if (String(m, d + 12, 4, Charsets.ISO_8859_1) == "data" && len > 16 && names.getOrNull(idx - 1)?.contains("PrivateKeyUri") == true) {
                uri = String(m, d + 24, len - 16, Charsets.UTF_8).trim()
            }
            d += n
        }
        val text = uri ?: return null
        val mk = master.toByteArray(Charsets.UTF_8)
        val json = String(cbc(mk, mk, CsBase64.decode(text)), Charsets.UTF_8)
        fun field(name: String) = Regex(""""$name"\s*:\s*"([^"]*)"""").find(json)?.groupValues?.get(1) ?: throw IllegalStateException(name)
        val clientRand = field("ClientRand")
        val k1 = md5Mid(clientRand)
        val s = String(cbc(k1, k1, CsBase64.decode(field("ServerRand"))), Charsets.UTF_8)
        val k2 = md5Mid(clientRand + s)
        val key = CsBase64.decode(String(cbc(k2, k1, CsBase64.decode(field("PlainText"))), Charsets.UTF_8).trim())
        return key.takeIf { it.size == 16 }
    }

    private fun cbc(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }

    private fun md5Mid(s: String): ByteArray {
        val h = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder()
        for (x in h) { val v = x.toInt() and 255; hex.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15]) }
        return hex.substring(8, 24).toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------------------------------------ serving

    /** The sample holding file position [pos], or -1. */
    private fun sampleAt(l: Layout, pos: Long): Int {
        var lo = 0
        var hi = l.starts.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                pos < l.starts[mid] -> hi = mid - 1
                pos >= l.starts[mid] + l.lens[mid] -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    /** The first sample ending after [pos]. */
    private fun firstFrom(l: Layout, pos: Long): Int {
        var lo = 0
        var hi = l.starts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (l.starts[mid] + l.lens[mid] <= pos) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** Bytes [from, to] of the file, unscrambled. */
    private fun window(url: String, l: Layout, from: Long, to: Long): ByteArray {
        val key = l.key ?: return get(url, from, to, l.viaRelay).bytes
        val a = sampleAt(l, from).let { if (it < 0) from else l.starts[it] + (from - l.starts[it]) / 16 * 16 }
        val b = sampleAt(l, to).let { if (it < 0) to else l.starts[it] + (to - l.starts[it]) / 16 * 16 + 15 }
        val buf = get(url, a, b, l.viaRelay).bytes
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        var i = firstFrom(l, a)
        while (i < l.starts.size && l.starts[i] <= b) {
            val s = maxOf(l.starts[i], a)
            val e = minOf(l.starts[i] + l.lens[i], b + 1, a + buf.size)
            val len = ((e - s) / 16 * 16).toInt()
            if (len > 0) {
                val off = (s - a).toInt()
                val plain = cipher.doFinal(buf, off, len)
                System.arraycopy(plain, 0, buf, off, len)
            }
            i++
        }
        val start = (from - a).toInt()
        val end = minOf((to - a + 1).toInt(), buf.size)
        return if (start == 0 && end == buf.size) buf else buf.copyOfRange(start, maxOf(start, end))
    }

    /** Answers a player's request for [url] (a byte range or the whole file), unscrambled. */
    fun serve(out: OutputStream, url: String, range: String?, method: String) {
        val l = layout(url)
        if (l.size <= 0) throw IllegalStateException("size unknown")
        val m = range?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }
        var from = 0L
        var to = l.size - 1
        if (m != null) {
            val (x, y) = m.destructured
            if (x.isEmpty() && y.isNotEmpty()) from = maxOf(0, l.size - y.toLong())
            else { from = x.toLongOrNull() ?: 0; if (y.isNotEmpty()) to = minOf(y.toLong(), l.size - 1) }
        }
        if (from >= l.size || from > to) {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${l.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            return
        }
        val partial = m != null
        val head = StringBuilder()
            .append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            .append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${to - from + 1}\r\n")
            .apply { if (partial) append("Content-Range: bytes $from-$to/${l.size}\r\n") }
            .append("Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (method == "HEAD") { out.flush(); return }
        var pos = from
        while (pos <= to) {
            val end = minOf(to, pos + WINDOW - 1)
            val bytes = window(url, l, pos, end)
            if (bytes.isEmpty()) break
            out.write(bytes)
            pos += bytes.size
        }
        out.flush()
    }
}
