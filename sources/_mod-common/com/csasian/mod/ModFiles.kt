package com.csasian.mod

import com.lagradost.cloudstream3.app
import java.net.URI
import java.net.URLDecoder

/**
 * File links of the MoviesMod family of sites (MoviesMod, UHDMovies, MoviesLeech), shared by their
 * sources (compiled into each, like sources/_anime-common). Plain HTTP only, so it works in every app.
 *
 * A download button leads through a "link gate" (today en.thenaukriadda.in/?sid=…): a few WordPress
 * pages that each post a hidden form (`_lp_http`, then `_lp_http2` / `_lp_token` / `_lp_chain` /
 * `_lp_hop_index`), until one sets a cookie in script (`sc("lp-…","…",60)`) and offers `?lp_go=lp-…`.
 * That answer redirects in script to the file host, driveseed.org/r?key=…, which redirects to
 * /file/{id}. The file page offers:
 *  - "Cloud Download": a direct R2 file (pub-….r2.dev/…/name.mkv), seekable;
 *  - "Instant Download" (V1/V2): video-gen.xyz → video-seed.dev/?url=<Google video URL>, seekable.
 * Older gate pages used `s_343('name','value')` and `?go=`; both spellings are understood.
 */
object ModFiles {
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val headers = mapOf("User-Agent" to USER_AGENT)

    /** Set by tests to see each step (off in the apps). */
    var trace: ((String) -> Unit)? = null

    /** One playable file: which server it came from and its direct URL. */
    data class Stream(val server: String, val url: String)

    private val FORM = Regex("""<form[^>]*method="POST"[^>]*action="([^"]+)"[^>]*>(.*?)</form>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HIDDEN = Regex("""<input[^>]*name="([^"]+)"[^>]*value="([^"]*)"""")
    private val SET_COOKIE = Regex("""(?:sc|s_343)\(\s*["']([\w-]+)["']\s*,\s*["']([^"']+)["']""")
    private val GO = Regex("""[?&](lp_go|go)=([\w-]+)""")
    private val REPLACE = Regex("""location\.replace\(\s*["']([^"']+)["']""")

    /** The gate's own client: no cookie jar (OkHttp's jar replaces a Cookie header we write, and the
     *  gate's key cookie is set in script, so the jar never has it) and no automatic redirects. */
    private val gateClient by lazy {
        app.baseClient.newBuilder()
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** A page after following its redirects by hand, so cookies set along the way are kept (and
     *  deleted ones dropped, as a browser would) in [cookies]. Returns (final URL, body). */
    private suspend fun fetch(
        start: String,
        cookies: HashMap<String, String>,
        form: Map<String, String>? = null,
        referer: String? = null,
    ): Pair<String, String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        var url = start
        var data = form
        repeat(8) {
            val builder = okhttp3.Request.Builder().url(url).header("User-Agent", USER_AGENT)
            referer?.let { builder.header("Referer", it) }
            if (cookies.isNotEmpty()) builder.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            data?.let { fields ->
                val body = okhttp3.FormBody.Builder()
                fields.forEach { (k, v) -> body.add(k, v) }
                builder.post(body.build())
            }
            gateClient.newCall(builder.build()).execute().use { res ->
                for (line in res.headers("Set-Cookie")) {
                    val name = line.substringBefore('=').trim()
                    val value = line.substringAfter('=', "").substringBefore(';').trim()
                    val gone = Regex("""(?i)max-age=0|expires=[^;]*19(?:70|69)""").containsMatchIn(line) || value.isEmpty() || value == "deleted"
                    if (gone) cookies.remove(name) else if (name.isNotEmpty()) cookies[name] = value
                }
                val location = res.header("Location")
                trace?.invoke("${if (data != null) "POST" else "GET"} ${res.code} $url -> ${location ?: "(page)"} cookies=${cookies.keys}")
                if (res.code !in 300..399 || location.isNullOrBlank()) return@withContext url to (res.body?.string() ?: "")
                url = URI(url).resolve(location).toString()
                data = null // a redirect after a form post is followed with GET
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    /** A gate link (…?sid=…) to the file host page it opens, or null when the gate changed. */
    suspend fun passGate(gateUrl: String): String? {
        val cookies = HashMap<String, String>()
        var (pageUrl, html) = fetch(gateUrl, cookies)
        var hops = 0
        // Post each hidden form until a page offers the final "go" link.
        while (!GO.containsMatchIn(html) && hops < 6) {
            val form = FORM.findAll(html).firstOrNull { f -> HIDDEN.findAll(f.groupValues[2]).any { it.groupValues[1].startsWith("_") } }
                ?: return null
            val fields = HIDDEN.findAll(form.groupValues[2]).associate { it.groupValues[1] to unescape(it.groupValues[2]) }
            val next = fetch(form.groupValues[1], cookies, fields, pageUrl)
            pageUrl = next.first
            html = next.second
            hops++
        }
        val go = GO.find(html) ?: return null.also { trace?.invoke("no go link after $hops hops at $pageUrl") }
        SET_COOKIE.find(html)?.let { cookies[it.groupValues[1]] = it.groupValues[2].replace("\\/", "/") }
        val origin = URI(pageUrl).let { "${it.scheme}://${it.host}" }
        trace?.invoke("setting script cookie: " + SET_COOKIE.find(html)?.groupValues?.get(1) + " before go; jar=" + cookies.keys)
        val (answerUrl, answer) = fetch("$origin/?${go.groupValues[1]}=${go.groupValues[2]}", cookies, referer = pageUrl)
        val target = REPLACE.find(answer)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: answerUrl.takeIf { !it.contains(URI(pageUrl).host) }
        trace?.invoke("go sent cookies=${cookies.keys}; answer at $answerUrl: " + (Regex("<title>([^<]*)").find(answer)?.groupValues?.get(1) ?: "") + " | " + answer.substringAfter("<body", "").replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").take(200))
        return target?.takeIf { it.startsWith("http") }
    }

    /**
     * A file host link to its direct streams. driveseed.org/r?key=… redirects (in script) to one file,
     * /file/{id}; /l?id=… to a list of files, /list/{id} (a whole season), where [episode] picks the
     * file named …E{nn}… (or the only one).
     */
    suspend fun hostStreams(hostUrl: String, episode: Int? = null): List<Stream> {
        var res = app.get(hostUrl, headers = headers)
        REPLACE.find(res.text)?.groupValues?.get(1)?.let { next ->
            if (next.contains("404")) return emptyList()
            res = app.get(URI(res.url).resolve(next).toString(), headers = headers + ("Referer" to res.url))
        }
        if (res.url.contains("/list/")) {
            val files = res.document.select("a[href*=/file/]").map { it.text().trim() to URI(res.url).resolve(it.attr("href")).toString() }.distinctBy { it.second }
            val pick = when {
                files.size == 1 -> files[0]
                episode != null -> files.firstOrNull { Regex("""(?i)(?:E|EP|Episode[ .]?)0*$episode(?!\d)""").containsMatchIn(it.first) }
                else -> null
            } ?: return emptyList<Stream>().also { trace?.invoke("list ${res.url}: no file for episode $episode in ${files.map { it.first.take(30) }}") }
            res = app.get(pick.second, headers = headers + ("Referer" to res.url))
        }
        val doc = res.document
        val out = ArrayList<Stream>()
        val instant = ArrayList<Pair<String, String>>()
        for (a in doc.select("a[href]")) {
            val label = a.text().trim()
            val href = a.attr("href").trim()
            when {
                label.contains("Cloud Download", true) && href.startsWith("http") -> out += Stream("Cloud", href)
                label.contains("Instant Download", true) && href.startsWith("http") ->
                    instant += (if (label.contains("V2", true)) "Instant V2" else "Instant") to href
            }
        }
        // Instant links redirect to video-seed.dev/?url=<the Google video URL>.
        for ((server, link) in instant) {
            val landed = runCatching { app.get(link, headers = headers).url }.getOrNull() ?: continue
            val direct = Regex("""[?&]url=([^&]+)""").find(landed)?.groupValues?.get(1)?.let { URLDecoder.decode(it, "UTF-8") }
                ?: landed.takeIf { it.contains("googleusercontent") }
            if (direct != null && direct.startsWith("http")) out += Stream(server, direct)
        }
        return out.distinctBy { it.url }
    }

    /** Gate link → streams (empty when anything on the way is gone); [episode] for season lists. */
    suspend fun streams(gateUrl: String, episode: Int? = null): List<Stream> {
        val host = runCatching { passGate(gateUrl) }.getOrNull() ?: return emptyList()
        return runCatching { hostStreams(host, episode) }.getOrDefault(emptyList())
    }

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'")
}
