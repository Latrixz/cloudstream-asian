package com.anizone

import com.csasian.shared.CsBackup
import com.csasian.shared.CsCategories
import com.csasian.shared.CsSearch
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

/**
 * AniZone (anizone.to) is a Laravel Livewire site whose pages carry their data as JSON for Alpine
 * (`name: JSON.parse('…')`, JS-escaped):
 *  - home:     `latestEpisodes` (each with its `anime`) and `items` ("Latest Anime")
 *  - /anime:   the "Anime Index" (`items`, 24, A-Z); `?search=` works in the URL, but sorting and
 *              further pages go through Livewire: POST /livewire/update with the component's snapshot,
 *              `updates: {sort}` (answers with a `filters-reset` event holding the items) and
 *              `calls: loadPage(cursor)` (an `items-loaded` event); needs the page's CSRF token and cookies.
 *  - /anime/{id}: details; the first 24 episodes as JSON and "N Episodes"; episodes are /anime/{id}/{n}.
 *  - an episode page has `vidstackPlayer(JSON.parse('{src: …master.m3u8, subtitles: [{title, language,
 *    format: srt, file}]}'))`. The HLS needs no headers and carries many audio tracks (ja, en, es, fr…).
 * Items marked `is_unsafe` are left out.
 */
class AnizoneProvider : MainAPI() {
    override var mainUrl = "https://anizone.to"
    override var name = "AniZone CS"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val mapper = ObjectMapper()
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val pageHeaders get() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")

    /**
     * A page of the site. About one request in six hangs with no answer (seen 2026-12-12) while the rest answer
     * in a second, so a request that hasn't answered in 8 s is given up and asked again (up to three tries).
     * The retries go over a new connection each: a stuck HTTP/2 connection would otherwise stall them all.
     */
    private suspend fun fetch(url: String): com.lagradost.nicehttp.NiceResponse {
        var last: Throwable? = null
        repeat(3) { attempt ->
            try {
                val http = if (attempt == 0) app else freshHttp
                return http.get(url, headers = pageHeaders, timeout = if (attempt < 2) 8L else 20L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: ErrorLoadingException("AniZone did not answer")
    }

    /** Requests that never reuse a connection (HTTP/1.1, nothing kept in the pool). */
    private val freshClient by lazy {
        app.baseClient.newBuilder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectionPool(okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.SECONDS))
            .build()
    }
    private val freshHttp by lazy { com.lagradost.nicehttp.Requests(baseClient = freshClient, defaultHeaders = app.defaultHeaders) }

    // Rows named as the site names them: the home page's two lists, then the Anime Index sorts.
    override val mainPage = mainPageOf(
        "home:episodes" to "Latest Episodes",
        "home:anime" to "Latest Anime",
        "sort:added-desc" to "Last Added",
        "sort:release-desc" to "Latest Release",
    )

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        com.csasian.shared.CsMore.wrap(this, request, page, rowPage(page, request))

    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        if (data.startsWith("home:")) {
            if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
            val html = fetch("$mainUrl/").text
            if (data == "home:episodes") {
                // Latest episodes → their shows, newest first, each once. Their show comes without its cover here:
                // it is taken from the page's "Latest Anime" list, else from the show's own page (kept), else the
                // episode's still.
                val known = jsonVar(html, "items")?.mapNotNull { a -> a.text("slug")?.let { it to a.text("cover") } }.orEmpty().toMap()
                val eps = jsonVar(html, "latestEpisodes")?.toList().orEmpty().distinctBy { it["anime"]?.text("slug") }
                val gate = kotlinx.coroutines.sync.Semaphore(4)
                val items = kotlinx.coroutines.coroutineScope {
                    eps.map { ep ->
                        async {
                            val anime = ep["anime"] ?: return@async null
                            val slug = anime.text("slug") ?: return@async null
                            val cover = known[slug] ?: covers[slug] ?: gate.withPermit { coverOf(slug) }
                            cards(listOf(anime)).firstOrNull()?.also { it.posterUrl = csPoster(cover ?: ep.text("snapshot")) }
                        }
                    }.map { it.await() }.filterNotNull()
                }
                return newHomePageResponse(request.name, items, false)
            }
            return newHomePageResponse(request.name, cards(jsonVar(html, "items")?.toList().orEmpty()), false)
        }
        val (items, more) = index.page(data.removePrefix("sort:"), page)
        return newHomePageResponse(request.name, cards(items), more)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    // Page 1 also searches the English title when the query is in another language (shared/CsSearch.kt).
    // The site's search shows its first 24 matches; further pages would need Livewire calls.
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> =
        CsSearch.withExtra(query, page, lang) { q, p ->
            if (q.isBlank() || p > 1) return@withExtra emptyList<SearchResponse>() to false
            val html = fetch("$mainUrl/anime?search=${URLEncoder.encode(q.trim(), "UTF-8")}").text
            cards(jsonVar(html, "items")?.toList().orEmpty()) to false
        }

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    override suspend fun load(url: String): LoadResponse =
        com.csasian.shared.CsMore.load(this, url) ?: loadShow(url).also { CsBackup.remember(this, it) }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        loadOwnLinks(data, subtitleCallback, callback)
    }

    // ---------------------------------------------------------------- details

    private suspend fun loadShow(url: String): LoadResponse {
        val showUrl = url.substringBefore('#').trimEnd('/')
        val html = fetch(showUrl).text
        val doc = org.jsoup.Jsoup.parse(html, showUrl)
        val titles = Regex("""titles:\s*JSON\.parse\('(.*?)'\)""").find(html)?.groupValues?.get(1)?.let { parseJs(it) }
        val title = titles?.let { pickTitle(it, null) }
            ?: doc.selectFirst("title")?.text()?.substringBefore(" — ")?.trim()
            ?: throw ErrorLoadingException("Title not found")
        // The page has a wide banner (in the backdrop, 1900×497) and the cover (400×598).
        val banner = doc.selectFirst("div.absolute img[src*=/images/anime/]")?.attr("src")
        val cover = doc.select("img[src*=/images/anime/]").map { it.attr("src") }.firstOrNull { it != banner } ?: banner
        val tags = doc.select("a[href*=/tag/]").map { it.text().trim() }.filter { it.isNotBlank() && !CsCategories.isAdult(it) }.distinct()
        val texts = doc.select("main span, main div").map { it.ownText().trim() }.filter { it.isNotEmpty() }
        val year = texts.firstNotNullOfOrNull { Regex("""^(19|20)\d{2}$""").find(it)?.value?.toIntOrNull() }
        val status = when {
            texts.any { it.equals("Ongoing", true) } -> ShowStatus.Ongoing
            texts.any { it.equals("Completed", true) } -> ShowStatus.Completed
            else -> null
        }
        val plot = doc.select("main div, main p").map { it.ownText().trim() }
            .firstOrNull { it.length > 80 && !it.contains("adblock", true) && !it.contains("{") }

        val listed = jsonVar(html, "items")?.toList().orEmpty().filter { it["url"]?.asText()?.contains("/anime/") == true }
        val episodes = listed.mapNotNull { ep ->
            if (ep["is_unsafe"]?.asBoolean() == true) return@mapNotNull null
            val slug = ep.text("slug") ?: return@mapNotNull null
            val epTitles = ep["title_list"]?.takeIf { it.isObject && it.size() > 0 }?.let { pickTitle(it, null) }
            newEpisode("$showUrl/$slug") {
                name = epTitles ?: if (ep.text("type") == "Regular Episode" || ep.text("type") == null) "Episode $slug" else "${ep.text("type")} $slug"
                episode = slug.toIntOrNull()
                posterUrl = ep.text("snapshot")
                description = ep.text("summary")
                addDate(ep.text("air_date"))
            }
        }.toMutableList()
        // The page lists the first 24; the rest follow the same numbering (/anime/{id}/{n}).
        val total = Regex("""(\d+)\s+Episodes?\b""").find(html)?.groupValues?.get(1)?.toIntOrNull()
        val more = Regex("""hasMore:\s*true""").containsMatchIn(html)
        val last = episodes.mapNotNull { it.episode }.maxOrNull() ?: 0
        if (more && total != null && total > last) {
            for (n in (last + 1)..total) episodes += newEpisode("$showUrl/$n") { name = "Episode $n"; episode = n }
        }
        if (episodes.isEmpty()) throw ErrorLoadingException("No episodes yet")
        val movie = episodes.size == 1 && texts.any { it.equals("Movie", true) }
        if (movie) {
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, episodes[0].data) {
                posterUrl = csPoster(cover); backgroundPosterUrl = csPoster(banner); this.plot = plot; this.year = year; this.tags = tags
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            posterUrl = csPoster(cover)
            backgroundPosterUrl = csPoster(banner)
            this.plot = plot
            this.year = year
            this.tags = tags
            showStatus = status
        }
    }

    // ---------------------------------------------------------------- links

    private suspend fun loadOwnLinks(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = fetch(data).text
        val player = Regex("""vidstackPlayer\(JSON\.parse\('(.*?)'\)\)""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            ?.let { parseJs(it) } ?: return false
        val src = player.text("src")?.takeIf { it.startsWith("http") } ?: return false
        player["subtitles"]?.forEach { s ->
            val file = s.text("file") ?: return@forEach
            subtitleCallback(newSubtitleFile(s.text("title") ?: s.text("language") ?: "Subtitles", file))
        }
        // Name the audio tracks the stream carries (switch them in the player).
        val audio = runCatching {
            Regex("""TYPE=AUDIO[^\n]*NAME="([^"]+)"""").findAll(app.get(src, headers = pageHeaders, timeout = 6L).text)
                .map { it.groupValues[1] }.toList()
        }.getOrDefault(emptyList())
        val label = when {
            audio.size > 3 -> "Multi-audio: ${audio.take(3).joinToString(", ")} +${audio.size - 3} (switch audio)"
            audio.size >= 2 -> "${audio.joinToString(", ")} (switch audio)"
            else -> null
        }
        callback(
            newExtractorLink(name, listOfNotNull(name, label).joinToString(" · "), src, ExtractorLinkType.M3U8) {
                quality = Qualities.P1080.value
                headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
            },
        )
        return true
    }

    /** Covers found on shows' own pages, by show. */
    private val covers = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** A show's cover from its page: the picture that isn't the backdrop banner. */
    private suspend fun coverOf(slug: String): String? = runCatching {
        val doc = app.get("$mainUrl/anime/$slug", headers = pageHeaders, timeout = 6L).document
        val banner = doc.selectFirst("div.absolute img[src*=/images/anime/]")?.attr("src")
        doc.select("img[src*=/images/anime/]").map { it.attr("src") }.firstOrNull { it != banner }
    }.getOrNull()?.also { covers[slug] = it }

    // ---------------------------------------------------------------- the Anime Index through Livewire

    private val index = IndexPager()

    /** Sorted pages of the Anime Index. Each sort keeps its Livewire snapshot and the cursor of the next page. */
    private inner class IndexPager {
        private val lock = Mutex()
        private var csrf: String? = null
        private var cookies: String? = null
        private val state = HashMap<String, Pair<String, ArrayList<String?>>>() // sort → (snapshot, cursors by page)
        private val pages = HashMap<String, HashMap<Int, Pair<List<JsonNode>, Boolean>>>()

        suspend fun page(sort: String, page: Int): Pair<List<JsonNode>, Boolean> = lock.withLock {
            pages[sort]?.get(page)?.let { return@withLock it }
            if (page == 1 || state[sort] == null) start(sort)
            // Walk forward from the last page known for this sort.
            var have = pages[sort]?.keys?.maxOrNull() ?: 0
            while (have < page) {
                val (snap, cursors) = state[sort] ?: break
                val cursor = cursors.getOrNull(have - 1) ?: break // the cursor after page `have`
                val c = call(snap, emptyMap(), listOf(mapOf("path" to "", "method" to "loadPage", "params" to listOf(cursor))))
                val event = event(c, "items-loaded") ?: break
                have++
                record(sort, have, c["snapshot"].asText(), event)
            }
            pages[sort]?.get(page) ?: (emptyList<JsonNode>() to false)
        }

        private suspend fun start(sort: String) {
            val res = fetch("$mainUrl/anime")
            val html = res.text
            csrf = Regex("""name="csrf-token" content="([^"]+)"""").find(html)?.groupValues?.get(1)
            cookies = res.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            val snap = Regex("""wire:snapshot="([^"]+)"""").findAll(html).map { unescapeHtml(it.groupValues[1]) }
                .firstOrNull { it.contains("anime-index") } ?: return
            val c = call(snap, mapOf("sort" to sort), emptyList())
            val event = event(c, "filters-reset") ?: return
            pages[sort] = HashMap()
            state[sort] = c["snapshot"].asText() to arrayListOf()
            record(sort, 1, c["snapshot"].asText(), event)
        }

        private fun record(sort: String, page: Int, snapshot: String, event: JsonNode) {
            val items = event["items"]?.toList().orEmpty()
            val more = event["hasMore"]?.asBoolean() == true
            val cursors = state[sort]?.second ?: arrayListOf()
            while (cursors.size < page) cursors.add(null)
            cursors[page - 1] = event["nextCursor"]?.takeIf { !it.isNull }?.asText()
            state[sort] = snapshot to cursors
            pages.getOrPut(sort) { HashMap() }[page] = items to more
        }

        private fun event(component: JsonNode, name: String): JsonNode? =
            component["effects"]?.get("dispatches")?.firstOrNull { it["name"]?.asText() == name }?.get("params")

        private suspend fun call(snapshot: String, updates: Map<String, Any>, calls: List<Map<String, Any>>): JsonNode {
            val body = mapper.writeValueAsString(
                mapOf("_token" to csrf, "components" to listOf(mapOf("snapshot" to snapshot, "updates" to updates, "calls" to calls))),
            )
            val text = withContext(Dispatchers.IO) {
                val req = okhttp3.Request.Builder().url("$mainUrl/livewire/update")
                    .header("User-Agent", userAgent).header("Referer", "$mainUrl/anime")
                    .header("X-Livewire", "true").header("X-CSRF-TOKEN", csrf ?: "")
                    .apply { cookies?.takeIf { it.isNotBlank() }?.let { header("Cookie", it) } }
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                var last: Exception? = null
                var text: String? = null
                for (attempt in 0 until 3) {
                    val client = if (attempt == 0) livewireClient else livewireFresh
                    try { text = client.newCall(req).execute().use { it.body?.string().orEmpty() }; break }
                    catch (e: java.io.IOException) { last = e }
                }
                text ?: throw last ?: java.io.IOException("AniZone did not answer")
            }
            return mapper.readTree(text)["components"][0]
        }
    }

    /** No cookie jar: it would replace the session cookie header written above. */
    private val livewireClient by lazy { app.baseClient.newBuilder().cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()
    }
    private val livewireFresh by lazy {
        freshClient.newBuilder().cookieJar(okhttp3.CookieJar.NO_COOKIES).callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build() }

    // ---------------------------------------------------------------- parsing

    private fun cards(list: List<JsonNode>): List<SearchResponse> =
        list.mapNotNull { item ->
            if (item["is_unsafe"]?.asBoolean() == true) return@mapNotNull null
            val slug = item.text("slug") ?: return@mapNotNull null
            val title = pickTitle(item["title_list"], item.text("main_title")) ?: return@mapNotNull null
            if (CsCategories.isAdultTitle(title)) return@mapNotNull null
            val type = if (item.text("type")?.contains("Movie", true) == true) TvType.AnimeMovie else TvType.Anime
            newAnimeSearchResponse(title, "$mainUrl/anime/$slug", type) {
                posterUrl = csPoster(item.text("cover"))
                year = item["start_year"]?.asInt()?.takeIf { it > 0 }
            }
        }.distinctBy { it.url }

    /** English ("1") first, then romaji ("5"), then the main title. The site writes ' as `. */
    private fun pickTitle(list: JsonNode?, main: String?): String? =
        (list?.takeIf { it.isObject }?.let { l -> l.text("1") ?: l.text("5") } ?: main
            ?: list?.takeIf { it.isObject }?.fields()?.asSequence()?.firstOrNull()?.value?.asText())?.replace('`', '\'')

    /** `name: JSON.parse('…')` in a page → its JSON. */
    private fun jsonVar(html: String, name: String): JsonNode? =
        Regex("""\b${Regex.escape(name)}:\s*JSON\.parse\('(.*?)'\)""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.let { parseJs(it) }

    /** A JS single-quoted string literal's body ('"…\/…') → JSON. */
    private fun parseJs(literal: String): JsonNode? = runCatching {
        val sb = StringBuilder(literal.length)
        var i = 0
        while (i < literal.length) {
            val c = literal[i]
            if (c == '\\' && i + 1 < literal.length) {
                val n = literal[i + 1]
                when (n) {
                    'u' -> if (i + 5 < literal.length) {
                        sb.append(literal.substring(i + 2, i + 6).toInt(16).toChar()); i += 6; continue
                    }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                    '\'' -> { sb.append('\''); i += 2; continue }
                    '/' -> { sb.append('/'); i += 2; continue }
                    else -> { sb.append(n); i += 2; continue }
                }
            }
            sb.append(c); i++
        }
        mapper.readTree(sb.toString())
    }.getOrNull()

    private fun unescapeHtml(s: String) =
        s.replace("&quot;", "\"").replace("&#039;", "'").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")

    private fun JsonNode.text(field: String): String? =
        this[field]?.takeIf { !it.isNull && !it.isContainerNode }?.asText()?.trim()?.takeIf { it.isNotEmpty() }
}
