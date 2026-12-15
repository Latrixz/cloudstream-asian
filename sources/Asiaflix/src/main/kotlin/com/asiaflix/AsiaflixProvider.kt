package com.asiaflix

import com.csasian.shared.CsBackup
import com.csasian.shared.CsBase64
import com.csasian.shared.CsCategories
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

/**
 * Asiaflix (asiaflix.net) is an Angular site over its own JSON API, api.asiaflix.net/v1, which answers when a
 * request carries `x-access-control: web`:
 *  - /home: rows ("Latest Updates", "Top 10 Trending Shows", "K-Dramas", "Mainland China", "Thailand", "Japanese")
 *  - /drama/dynamic-fetch?type=latest updates&page=N and /drama/list?country=…&page=N: paged lists
 *    ({currentPage, hasNext, body: [show]})
 *  - /drama/search?q=…&page=N: search, same shape
 *  - /drama/detail?slug=…: a show with `episodes` [{number, type SUB|RAW, streamUrls: [{source, url}]}]
 *  - /drama/get-stream-url?value=base64(url, or the id for source "kisskh")&server=source:
 *    {sources: [{url, isM3U8, isTickCounter}], subtitles}. Its links go through the site's own proxy.
 * Show pages are /drama/{slug}, episodes /drama/{slug}/episode-{n}.
 */
class AsiaflixProvider : MainAPI() {
    override var mainUrl = "https://asiaflix.net"
    override var name = "Asiaflix"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val api = "https://api.asiaflix.net/v1"
    private val mapper = ObjectMapper()
    private val apiHeaders = mapOf(
        "x-access-control" to "web",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
    )

    // Rows named as the site names them: its home rows, then the other countries of its menu.
    override val mainPage = mainPageOf(
        "home:Latest Updates" to "Latest Updates",
        "home:Top 10 Trending Shows" to "Top 10 Trending Shows",
        "country:South Korea" to "K-Dramas",
        "country:China" to "Mainland China",
        "country:Thailand" to "Thailand",
        "country:Japan" to "Japanese",
        "country:Taiwan" to "Taiwan",
        "country:Hong Kong" to "Hong Kong",
        "country:Philippines" to "Philippines",
    )

    private suspend fun json(path: String, timeout: Long = 15L): JsonNode =
        mapper.readTree(app.get("$api$path", headers = apiHeaders, timeout = timeout).text)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        com.csasian.shared.CsMore.wrap(this, request, page, rowPage(page, request))

    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val latest = data == "home:Latest Updates"
        if (data.startsWith("home:") && (page == 1 || !latest)) {
            // Page 1 of "Latest Updates" comes with the home page; its further pages are the site's (slow) full list.
            if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
            val title = data.removePrefix("home:")
            val row = json("/home").firstOrNull { it["title"]?.asText() == title }
            return newHomePageResponse(request.name, cards(row?.get("data")), latest)
        }
        val res = when {
            latest -> json("/drama/dynamic-fetch?type=${enc("latest updates")}&page=$page&limit=30", timeout = 40L)
            else -> json("/drama/list?country=${enc(data.removePrefix("country:"))}&page=$page&limit=30")
        }
        return newHomePageResponse(request.name, cards(res["body"]), res["hasNext"]?.asBoolean() == true)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, more) = searchPage(query, page)
        return newSearchResponseList(items, more)
    }

    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val q = query.trim().ifEmpty { return emptyList<SearchResponse>() to false }
        // The site's search matches any one of the words, the commonest first: "Love in Disguise" gives ten other
        // "love" shows and not the show itself. In quotes it looks for the words together ("Love in Disguise" gives
        // both shows of that name), so that is asked as well and comes first; on the first page the titles holding
        // every word come before the rest, the one named exactly first.
        val words = q.lowercase().split(Regex("""\s+""")).map { norm(it) }.filter { it.isNotEmpty() }
        val phrase = q.replace("\"", "").takeIf { page == 1 && words.size > 1 }
        val (res, together) = coroutineScope {
            val together = phrase?.let { p -> async { runCatching { json("/drama/search?q=${enc("\"$p\"")}&page=1") }.getOrNull() } }
            json("/drama/search?q=${enc(q)}&page=$page") to together?.await()
        }
        val found = (cards(together?.get("body")) + cards(res["body"])).distinctBy { it.url }
        if (page > 1) return found to (res["hasNext"]?.asBoolean() == true)
        val whole = norm(q)
        val ranked = found.sortedBy { r ->
            val name = norm(r.name)
            when {
                name == whole -> 0
                words.all { it in name } -> 1
                else -> 2
            }
        }
        return ranked to (res["hasNext"]?.asBoolean() == true)
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun cards(list: JsonNode?): List<SearchResponse> =
        list?.mapNotNull { show ->
            val slug = show.text("slug") ?: return@mapNotNull null
            val title = show.text("name") ?: return@mapNotNull null
            if (CsCategories.isAdultTitle(title)) return@mapNotNull null
            val movie = show.text("type")?.contains("movie", true) == true
            newTvSeriesSearchResponse(title, "$mainUrl/drama/$slug", if (movie) TvType.Movie else TvType.AsianDrama) {
                posterUrl = csPoster(show.text("image") ?: show.text("coverImage"))
                year = show.text("releaseYear")?.toIntOrNull()
            }
        }.orEmpty().distinctBy { it.url }

    // ---------------------------------------------------------------- details

    private val details = java.util.concurrent.ConcurrentHashMap<String, JsonNode>()

    private suspend fun detail(slug: String): JsonNode =
        details[slug] ?: json("/drama/detail?slug=${enc(slug)}").also {
            if (it["slug"] == null) throw ErrorLoadingException("Show not found")
            details[slug] = it
        }

    private fun slugOf(url: String) = url.substringAfter("/drama/").substringBefore('/').substringBefore('?')

    override suspend fun load(url: String): LoadResponse =
        com.csasian.shared.CsMore.load(this, url) ?: loadShow(url).also { CsBackup.remember(this, it) }

    private suspend fun loadShow(url: String): LoadResponse {
        val slug = slugOf(url)
        details.remove(slug) // fresh episodes on every open
        val show = detail(slug)
        val title = show.text("name") ?: throw ErrorLoadingException("Title not found")
        val genres = show["genres"]?.mapNotNull { g -> g.text("name")?.replaceFirstChar { it.uppercase() } }.orEmpty()
            .filter { !CsCategories.isAdult(it) }
        val plot = show.text("description")
        val year = show.text("releaseYear")?.toIntOrNull()
        val status = when (show.text("status")?.lowercase()) {
            "ongoing" -> ShowStatus.Ongoing
            "completed" -> ShowStatus.Completed
            else -> null
        }
        val showUrl = "$mainUrl/drama/$slug"
        val eps = show["episodes"]?.toList().orEmpty().filter { (it["streamUrls"]?.size() ?: 0) > 0 }
        val episodes = eps.mapNotNull { ep ->
            val n = ep["number"]?.asDouble() ?: return@mapNotNull null
            val num = if (n % 1.0 == 0.0) n.toInt().toString() else n.toString()
            newEpisode("$showUrl/episode-$num") {
                name = ep.text("title") ?: "Episode $num" + if (ep.text("type") == "RAW") " (RAW)" else ""
                episode = n.toInt()
                addDate(ep.text("epUploadDate")?.take(10))
            }
        }.sortedBy { it.episode }
        if (episodes.isEmpty()) throw ErrorLoadingException("No episodes yet")
        val poster = csPoster(show.text("image"))
        val backdrop = csPoster(show.text("coverImage"))
        if (show.text("type")?.contains("movie", true) == true && episodes.size == 1) {
            return newMovieLoadResponse(title, url, TvType.Movie, episodes[0].data) {
                posterUrl = poster; backgroundPosterUrl = backdrop; this.plot = plot; this.year = year; tags = genres
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            posterUrl = poster
            backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            tags = genres
            showStatus = status
        }
    }

    // ---------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        loadOwnLinks(data, isCasting, subtitleCallback, callback)
    }

    private suspend fun loadOwnLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val slug = slugOf(data)
        val num = data.substringAfterLast("/episode-").toDoubleOrNull() ?: return false
        val ep = detail(slug)["episodes"]?.firstOrNull { it["number"]?.asDouble() == num } ?: return false
        val servers = ep["streamUrls"]?.toList().orEmpty()
        val subs = HashSet<String>()
        val found = coroutineScope {
            servers.map { s ->
                async {
                    // A server is given 20 s in all: the app waits for every one before it plays, so one that hangs
                    // (the site's lookup sometimes answers after a minute, or never) held the whole episode up.
                    withTimeoutOrNull(SERVER_MS) { serverLinks(s, isCasting, subtitleCallback, callback, subs) } ?: false
                }
            }.awaitAll()
        }
        return found.any { it }
    }

    private suspend fun serverLinks(
        s: JsonNode,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        subs: HashSet<String>,
    ): Boolean {
        val source = s.text("source") ?: return false
        val url = s.text("url")?.let { if (it.startsWith("//")) "https:$it" else it }
        val value = if (source == "kisskh") s.text("id") ?: url else url
        value ?: return false
        // Newer shows play in one embedded player that the site's lookup doesn't answer for.
        if (url != null && EMBED.containsMatchIn(url)) {
            return runCatching { embedLinks(url, subtitleCallback, callback, subs) }.getOrDefault(false)
        }
        // Vidbasic's player carries its stream and subtitles sealed with a key of its own page; the site's
        // lookup for it answers 500.
        if (url != null && url.contains("vidbasic")) {
            if (runCatching { vidbasicLinks(url, subtitleCallback, callback, subs) }.getOrDefault(false)) return true
        }
        // The site's own lookup gives a direct stream, for the servers its own player asks it about; the
        // rest it shows in a frame, and asking cost up to 10 s each for nothing. The embed pages
        // themselves are the fallback.
        val server = lookupServer(source, url)
        val res = if (server == null) null else runCatching {
            json("/drama/get-stream-url?value=${enc(CsBase64.encode(value.toByteArray()))}&server=${enc(server)}", timeout = 10L)
        }.getOrNull()
        var any = false
        res?.get("sources")?.forEach { src ->
            val link = src.text("url")?.takeIf { it.startsWith("http") } ?: return@forEach
            if (src["isTickCounter"]?.asBoolean() == true) return@forEach
            val m3u8 = src["isM3U8"]?.asBoolean() == true || link.contains(".m3u8")
            // Its proxy for a whole file answers 500 unless a part of it is asked for, and a phone's player
            // asks for none at the start: where the file itself opens from here, that is given instead.
            val direct = if (m3u8) null else direct(link)
            // Where it doesn't (Mixdrop's file opens only for the proxy), our small server on the device asks the
            // proxy for the file in parts (AsiaflixRelay). Not when casting: a TV can't reach that server.
            val relayed = direct == null && !m3u8 && AsiaflixRelay.needed(link)
            if (relayed && isCasting) return@forEach
            val playUrl = direct?.first ?: if (relayed) AsiaflixRelay.playUrl(link) else link
            callback(
                newExtractorLink(name, "$name ${label(source)}", playUrl, if (m3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    quality = Qualities.Unknown.value
                    referer = "$mainUrl/"
                    if (direct != null) {
                        referer = direct.second["Referer"] ?: referer
                        headers = direct.second
                    }
                },
            )
            any = true
        }
        res?.get("subtitles")?.forEach { sub ->
            val file = sub.text("src") ?: sub.text("url") ?: sub.text("file") ?: return@forEach
            if (synchronized(subs) { subs.add(file) }) {
                subtitleCallback(newSubtitleFile(sub.text("label") ?: sub.text("lang") ?: "English", file))
            }
        }
        if (!any && url != null && url.startsWith("http")) {
            any = runCatching { loadExtractor(url, "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)
        }
        return any
    }

    /**
     * The name its lookup knows a server by, as the site's own player gives it ("asiaflix-streamwish" is "streamwish",
     * "Streamwish" too, a Vidmoly page "vidmoly"), or null for the servers that player shows in a frame without asking.
     * Asked under the name as written ("asiaflix-streamwish", "Streamwish"), the lookup answered after half a minute or
     * not at all.
     */
    private fun lookupServer(source: String, url: String?): String? {
        val s = source.lowercase().trim()
        if (s == "kisskh") return s
        if (s.contains("asiaflix")) return s.substringAfterLast('-').trim().ifEmpty { null }
        if (s in LOOKED_UP) return s
        return url?.let { u -> LOOKED_UP_HOSTS.firstOrNull { u.contains(it) } }
    }

    /**
     * The proxy's address for a whole file carries the file's own and the headers it wants
     * (…/mp4-proxy?url=…&headers={"Referer": …}). Given when that answers here with them (Streamtape's does;
     * Mixdrop's is for the proxy's address alone).
     */
    private suspend fun direct(link: String): Pair<String, Map<String, String>>? = runCatching {
        if (!link.contains("/mp4-proxy?")) return null
        val query = link.substringAfter('?').split('&').associate {
            it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        val file = query["url"]?.takeIf { it.startsWith("http") } ?: return null
        val headers = query["headers"]?.let { h -> mapper.readTree(h).fields().asSequence().associate { it.key to it.value.asText() } }.orEmpty()
        val answer = app.get(file, headers = headers + ("Range" to "bytes=0-0"), timeout = 8L)
        val type = answer.headers["Content-Type"].orEmpty()
        if (answer.code in 200..299 && !type.contains("html")) file to headers else null
    }.getOrNull()

    /**
     * Vidbasic (vidbasic.top/embed/ID): its servers are `/3rdplayer.html?key=…&id=…&sub=…`, `key` the stream's address
     * and `sub` a subtitle's, sealed with AES (CBC) under the key and IV its player names; its own page asked with
     * `?sub` answers {tracks: [{file, label, lang}]}, sealed the same way.
     */
    private suspend fun vidbasicLinks(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        subs: HashSet<String>,
    ): Boolean {
        val origin = Regex("""^https?://[^/]+""").find(url)?.value ?: return false
        val page = app.get(url, headers = mapOf("Referer" to "$mainUrl/"), timeout = 10L).text
        val players = Regex("""(?:data-video|src)="(/3rdplayer\.html\?[^"]+)"""").findAll(page)
            .map { it.groupValues[1].replace("&amp;", "&") }.distinct().toList()
        var count = 0
        for (player in players) {
            val query = player.substringAfter('?').split('&').associate {
                it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }
            val stream = query["key"]?.let { unseal(it) }?.trim()?.takeIf { it.startsWith("http") } ?: continue
            count++
            callback(
                newExtractorLink(name, "$name Vidbasic" + if (count > 1) " $count" else "", stream, ExtractorLinkType.M3U8) {
                    quality = Qualities.Unknown.value
                    referer = "$origin/"
                },
            )
        }
        if (count == 0) return false
        runCatching {
            val sealed = app.get("$url?sub", headers = mapOf("Referer" to "$origin${players.first()}"), timeout = 10L).text.trim()
            mapper.readTree(unseal(sealed) ?: return@runCatching)["tracks"]?.forEach { t ->
                val file = t.text("file") ?: return@forEach
                if (synchronized(subs) { subs.add(file) }) subtitleCallback(newSubtitleFile(t.text("label") ?: t.text("lang") ?: "English", file))
            }
        }
        return true
    }

    private fun unseal(text: String): String? = runCatching {
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(VIDBASIC_KEY.toByteArray(), "AES"),
            javax.crypto.spec.IvParameterSpec(VIDBASIC_IV.toByteArray()),
        )
        String(cipher.doFinal(CsBase64.decode(text)), Charsets.UTF_8)
    }.getOrNull()

    /**
     * The embedded player (…/player_embed.php?episode=N): its page names the subtitle list (`subApi`), and
     * /player_source.php?episode=N answers {ok, src, list: [HLS on two CDNs]}. Both want the player as Referer.
     */
    private suspend fun embedLinks(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        subs: HashSet<String>,
    ): Boolean {
        val episode = EMBED.find(url)?.groupValues?.get(1) ?: return false
        val origin = Regex("""^https?://[^/]+""").find(url)?.value ?: return false
        val headers = mapOf("Referer" to url, "Origin" to origin)
        val page = app.get(url, headers = mapOf("Referer" to "$mainUrl/"), timeout = 15L).text
        val res = mapper.readTree(
            app.get("$origin/player_source.php?episode=$episode", headers = headers + ("Accept" to "application/json"), timeout = 15L).text,
        )
        if (res["ok"]?.asBoolean() != true) return false
        val list = (res["list"]?.mapNotNull { it.asText().takeIf { u -> u.startsWith("http") } }.orEmpty() +
            listOfNotNull(res.text("src"))).distinct()
        list.forEachIndexed { i, link ->
            callback(
                newExtractorLink(name, "$name Player" + if (i > 0) " ${i + 1}" else "", link, ExtractorLinkType.M3U8) {
                    quality = Qualities.Unknown.value
                    referer = "$origin/"
                },
            )
        }
        Regex("""subApi\s*=\s*"([^"]+)"""").find(page)?.groupValues?.get(1)?.replace("\\/", "/")?.let { api ->
            runCatching {
                mapper.readTree(app.get(api, headers = headers, timeout = 10L).text).forEach { sub ->
                    val file = sub.text("url") ?: return@forEach
                    if (synchronized(subs) { subs.add(file) }) {
                        val lang = sub.text("lang") ?: "en"
                        subtitleCallback(newSubtitleFile(if (lang.startsWith("en", true)) "English" else lang, file))
                    }
                }
            }
        }
        return list.isNotEmpty()
    }

    // "asiaflix-asianctv.net-streamwish" is the site's copy on Streamwish: named by the last part.
    private fun label(source: String) =
        (if (source.contains("asiaflix", true)) source.substringAfterLast('-') else source).trim().replaceFirstChar { it.uppercase() }

    companion object {
        private val EMBED = Regex("""/player_embed\.php\?episode=(\d+)""")
        private const val SERVER_MS = 20_000L
        private val LOOKED_UP = setOf("streamwish", "vidhide", "mixdrop", "streamtape")
        private val LOOKED_UP_HOSTS = listOf("vidmoly", "dramacool.men", "asianload.cfd", "vidbasic")
        private const val VIDBASIC_KEY = "94588293375053432799222445521289"
        private const val VIDBASIC_IV = "5259228356829423"
    }

    private fun JsonNode.text(field: String): String? =
        this[field]?.takeIf { !it.isNull && !it.isContainerNode }?.asText()?.trim()?.takeIf { it.isNotEmpty() }
}
