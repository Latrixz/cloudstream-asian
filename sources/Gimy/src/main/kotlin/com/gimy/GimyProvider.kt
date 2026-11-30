package com.gimy

import com.csasian.shared.csPoster
import com.csasian.shared.CsAdStrip
import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
import com.csasian.shared.CsMacCms
import com.csasian.shared.CsMore
import com.csasian.shared.CsQuality
import com.csasian.shared.CsSearch
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 剧迷 Gimy (gimyai.tw) is a MacCMS site with Traditional Chinese titles:
 *  - lists:   /explore/{id}-{area}-{by}-…-{page}-…-{year}.html (by: time_add, time, hits_week, hits)
 *  - ranking: /label/top.html; category pages: /genre/{id}.html
 *  - detail:  /detail/{vodId}.html (each line is a .route-title, then its .episodes-route)
 *  - player:  /play/{vodId}-{sid}-{nid}.html embeds `player_aaaa`, whose url is the m3u8 itself on
 *             the direct lines ("…雲").
 *
 * The "…線路" lines hold codes (JD-…, qsvip-…) or other platforms' pages for a parser: never used.
 *
 * The site's search page (/find/) is behind a Cloudflare challenge, which we leave alone. Searching
 * here matches titles on the pages the site shows every guest instead (ranking, category pages and the
 * all-time popular lists, plus every list opened in the app), so it finds popular and current titles,
 * not the whole library. (The sitemap has ids without titles.)
 */
class GimyProvider : MainAPI() {
    override var mainUrl = "https://gimyai.tw"
    override var name = "剧迷 Gimy"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Documentary)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    private val pageHeaders get() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
    private val mapper = ObjectMapper()

    // The options each list page offers.
    private val seriesAreas =
        listOf("中國大陸", "大陸", "韓國", "日本", "台灣", "香港", "美國", "歐美", "泰國", "英國", "法國", "新加坡", "越南", "其他")
    private val site = CsMacCms.Site(
        CsMacCms.Dash("/explore/", pageOne = false),
        types = listOf(
            CsMacCms.Type(
                "2", "電視劇",
                english = "TV Series", glyph = "📺",
                subtypes = listOf(
                    "13" to "陸劇", "20" to "韓劇", "16" to "美劇", "15" to "日劇", "14" to "台劇", "21" to "港劇",
                    "31" to "海外劇", "22" to "紀錄片",
                ),
                areas = seriesAreas,
            ),
            CsMacCms.Type(
                "1", "電影",
                english = "Movies", glyph = "🎬",
                subtypes = listOf(
                    "11" to "劇情片", "6" to "動作片", "9" to "科幻片", "7" to "喜劇片", "10" to "恐怖片",
                    "8" to "愛情片", "12" to "戰爭片", "24" to "動畫電影",
                ),
                areas = listOf("美國", "歐美", "韓國", "中國大陸", "大陸", "內地", "日本", "台灣", "香港", "泰國", "英國", "新加坡", "其他"),
            ),
            CsMacCms.Type("4", "動漫", english = "Anime", glyph = "🐉", areas = listOf("中國大陸", "中國", "大陸", "日本", "美國", "歐美", "台灣", "臺灣", "香港", "韓國")),
            CsMacCms.Type("29", "綜藝", english = "Variety", glyph = "🎤", areas = listOf("韓國", "中國大陸", "中國", "大陸", "日本", "美國", "歐美", "台灣", "臺灣", "香港")),
            CsMacCms.Type("34", "短劇", english = "Short Dramas", glyph = "📱", areas = seriesAreas),
            CsMacCms.Type("38", "AI漫劇", areas = seriesAreas, english = "AI Comic Dramas", glyph = "🐉"),
        ),
        years = CsMacCms.years(11),
        // The site's own words.
        names = mapOf(CsMacCms.TYPE to "類型", CsMacCms.AREA to "地區", CsMacCms.YEAR to "年份"),
        sorts = listOf("time_add" to "最新上架", "time" to "最近更新", "hits_week" to "本週人氣", "hits" to "總人氣"),
    )

    // Category browsing (shared/CsBrowse.kt): our own category page on CloudStream, the app's own on SkyStream Dev.
    private val browse = CsBrowse(this, name, site.sections, popularSort = "hits_week") { id, filters, query, page ->
        if (query.isBlank()) {
            listPage(site.url(mainUrl, id, filters, "", page), filters[CsMacCms.TYPE] ?: id)
        } else {
            findTitles(query, page) { it.section == id }
        }
    }

    override val mainPage = browse.mainPage(
        listOf(
            MainPageData("電視劇 · 本週人氣", "2|hits_week"),
            MainPageData("電視劇 · 最新上架", "2|time_add"),
            MainPageData("陸劇 · 最近更新", "13|time"),
            MainPageData("韓劇 · 最近更新", "20|time"),
            MainPageData("日劇 · 最近更新", "15|time"),
            MainPageData("美劇 · 最近更新", "16|time"),
            MainPageData("台劇 · 最近更新", "14|time"),
            MainPageData("港劇 · 最近更新", "21|time"),
            MainPageData("電影 · 本週人氣", "1|hits_week"),
            MainPageData("電影 · 最新上架", "1|time_add"),
            MainPageData("動漫 · 本週人氣", "4|hits_week"),
            MainPageData("動漫 · 最近更新", "4|time"),
            MainPageData("綜藝 · 本週人氣", "29|hits_week"),
            MainPageData("綜藝 · 最近更新", "29|time"),
            MainPageData("短劇 · 最新上架", "34|time_add"),
            MainPageData("AI漫劇 · 本週人氣", "38|hits_week"),
            MainPageData("紀錄片 · 最新上架", "22|time_add"),
        ),
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: CsMore.wrap(this, request, page, rowPage(page, request))

    // Categories SkyStream Dev shows itself (shared/CsCategories.kt); the engine finds these by name.
    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val id = request.data.substringBefore('|')
        val sort = request.data.substringAfter('|', "time")
        val (items, hasNext) = listPage(site.url(mainUrl, id, mapOf(CsCategories.SORT to sort), "", page), id)
        return newHomePageResponse(request.name, items, hasNext)
    }

    private suspend fun listPage(url: String, id: String): Pair<List<SearchResponse>, Boolean> {
        val document = getPage(url)
        val cards = document.cards(typeOf(id))
        synchronized(opened) { cards.forEach { opened[it.url] = it to sectionOf(id) } }
        return cards to (document.selectFirst(".pager a[rel=next]") != null)
    }

    // ---- Search ----

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    // Page 1 also searches the title in Chinese when it was typed in another language (shared/CsSearch.kt).
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> =
        CsSearch.withExtra(query, page, lang) { q, p -> findTitles(q, p) { true } }

    /** A title on one of the listed pages; [key] is its name for comparing, in Simplified Chinese. */
    private class Listed(val response: SearchResponse, val key: String, val section: String)

    private var listed: List<Listed> = emptyList()
    private var listedAt = 0L
    private var simplified: Map<Char, Char> = emptyMap()
    private val listedLock = Mutex()

    /** Titles from lists opened in the app (no extra requests): by URL, oldest dropped first. */
    private val opened = object : LinkedHashMap<String, Pair<SearchResponse, String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<SearchResponse, String>>?) = size > MAX_OPENED
    }

    private suspend fun findTitles(query: String, page: Int, wanted: (Listed) -> Boolean): Pair<List<SearchResponse>, Boolean> {
        if (page > 1) return emptyList<SearchResponse>() to false
        val pages = listedTitles()
        val key = compareKey(query)
        if (key.isEmpty()) return emptyList<SearchResponse>() to false
        val fromApp = synchronized(opened) { opened.values.toList() }
            .map { (card, section) -> Listed(card, compareKey(card.name), section) }
        return (pages + fromApp).distinctBy { it.response.url }
            .filter { wanted(it) && it.key.contains(key) }
            .sortedWith(compareByDescending<Listed> { it.key == key }.thenByDescending { it.key.startsWith(key) })
            .map { it.response } to false
    }

    /** The titles on the open list pages: a fixed, small set of pages, a few at a time, kept for hours. */
    private suspend fun listedTitles(): List<Listed> = listedLock.withLock {
        val now = System.currentTimeMillis()
        if (listed.isNotEmpty() && now - listedAt < LISTED_MS) return@withLock listed
        if (simplified.isEmpty()) simplified = loadSimplified()
        val gate = Semaphore(PARALLEL)
        val documents = LISTED_PAGES.amap { (path, id) ->
            id to gate.withPermit { attempt { getPage("$mainUrl$path") } }
        }
        val found = LinkedHashMap<String, Listed>()
        for ((pageId, document) in documents) {
            if (document == null) continue
            // The ranking page is one section per category ("cat-13"); other pages are all one type.
            val parts = document.select("section.top-col").ifEmpty { listOf(document.body()) }
            for (part in parts) {
                val id = Regex("""^cat-(\d+)""").find(part.id())?.groupValues?.get(1) ?: pageId
                part.cards(typeOf(id)).forEach { card ->
                    found.getOrPut(card.url) { Listed(card, compareKey(card.name), sectionOf(id)) }
                }
            }
        }
        if (found.isEmpty()) return@withLock listed
        listed = found.values.toList()
        // With a page missing, try again in a while.
        listedAt = if (documents.all { it.second != null }) now else now - LISTED_MS + RETRY_MS
        listed
    }

    private fun sectionOf(id: String): String = when (id) {
        in SERIES_SUBTYPES -> "2"
        in FILM_SUBTYPES -> "1"
        else -> id
    }

    /** The site's own Traditional → Simplified table (for its 簡 button). */
    private suspend fun loadSimplified(): Map<Char, Char> = attempt {
        val root = mapper.readTree(app.get("$mainUrl/template/gimyai/js/t2s.json?v=1", headers = pageHeaders).text)
        root.fields().asSequence()
            .filter { it.key.length == 1 && it.value.asText().length == 1 }
            .associate { it.key[0] to it.value.asText()[0] }
    }.orEmpty()

    private fun compareKey(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }.map { simplified[it] ?: it }.joinToString("")

    // ---- Details ----

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    // A "分类 Categories" card opens the category page (browse.load first: it checks who is asking).
    override suspend fun load(url: String): LoadResponse =
        browse.load(url) ?: CsMore.load(this, url) ?: loadPage(url).also { CsBackup.remember(this, it) }

    private suspend fun loadPage(url: String): LoadResponse {
        val detailUrl = url.substringBefore('#')
        val document = getPage(detailUrl)
        val title = document.selectFirst("h1.detail__title")?.text()?.trim().orEmpty()
            .ifBlank { throw ErrorLoadingException("找不到影片标题") }
        if (CsCategories.isAdultTitle(title)) throw ErrorLoadingException("此影片不提供")
        val lines = parseLines(document)
        if (lines.isEmpty()) throw ErrorLoadingException("此影片暂无可用的播放来源")

        val genreIds = document.select("nav.crumb a[href*=/genre/]").mapNotNull { genreId(it.attr("href")) }
        val type = genreIds.map { typeOf(it) }.let { types ->
            types.firstOrNull { it == TvType.Documentary } ?: types.firstOrNull() ?: TvType.TvSeries
        }
        val poster = imageOf(document.selectFirst(".detail__poster img"))
        fun info(label: String): Element? =
            document.select(".detail__meta > div").firstOrNull { it.selectFirst(".k")?.text()?.startsWith(label) == true }
        fun names(label: String, limit: Int) =
            info(label)?.select("a")?.map { it.text().trim() }?.filter { it.isNotEmpty() }?.distinct()?.take(limit).orEmpty()
        val status = info("狀態")?.ownText()?.trim()?.takeIf { it.isNotEmpty() }
        val plot = listOfNotNull(status?.let { "（$it）" }, document.selectFirst("[data-desc]")?.text()?.trim())
            .filter { it.isNotEmpty() }.joinToString("\n").ifBlank { null }
        val year = Regex("""\b(19|20)\d{2}\b""").find(info("類別")?.ownText().orEmpty())?.value?.toIntOrNull()
        val tags = (names("類別", 3) + listOfNotNull(info("地區")?.ownText(), info("語言")?.ownText()))
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val actors = (names("主演", 20).map { ActorData(Actor(it)) } +
            names("導演", 3).map { ActorData(Actor(it), roleString = "导演") }).ifEmpty { null }
        val recommended = document.select(".rail__track").firstOrNull()?.cards(type).orEmpty()
            .filter { it.url != detailUrl }.take(MAX_RECOMMENDATIONS)

        // Lines share one episode list; the most complete one is the canonical list. A film's lines only
        // differ in language or quality, so a film plays every entry.
        val canonical = episodeList(lines)
        val film = (type == TvType.Movie && lines.all { it.episodes.size <= MAX_FILM_ENTRIES }) ||
            (type == TvType.Documentary && lines.all { it.single })
        if (film) {
            return newMovieLoadResponse(title, detailUrl, type, "$detailUrl#movie") {
                posterUrl = csPoster(poster)
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = actors
                recommendations = recommended
            }
        }
        val episodes = canonical.mapIndexed { index, entry ->
            newEpisode("$detailUrl#ep=${URLEncoder.encode(episodeKey(entry.name), "UTF-8")}") {
                name = episodeName(entry.name)
                episode = index + 1
            }
        }
        return newTvSeriesLoadResponse(title, detailUrl, type, episodes) {
            posterUrl = csPoster(poster)
            this.plot = plot
            this.year = year
            this.tags = tags
            this.actors = actors
            recommendations = recommended
        }
    }

    // ---- Links ----

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data) // ▶ on a category's own page opens the category page again.
        if (CsMore.isMore(data)) return false
        return CsBackup.loadLinks(this, data, subtitleCallback, callback) { own -> ownLinks(data, own) }
    }

    // The supply networks splice ad clips into some playlists.
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = CsAdStrip.interceptor

    private suspend fun ownLinks(data: String, callback: (ExtractorLink) -> Unit): Boolean {
        val detailUrl = data.substringBefore('#')
        val fragment = data.substringAfter('#', "")
        val wanted = URLDecoder.decode(fragment.substringAfter("ep=", ""), "UTF-8")
        val targets = parseLines(getPage(detailUrl)).flatMap { line ->
            if (fragment == "movie") {
                line.episodes.map { entry -> "${line.label} ${entry.name}".trim() to entry }
            } else {
                val entry = line.episodes.firstOrNull { episodeKey(it.name) == wanted }
                    // "全集" on one line is "HD" on another: one entry holding everything.
                    ?: line.episodes.first().takeIf { line.single && wanted.none { it.isDigit() } }
                listOfNotNull(entry?.let { line.label to it })
            }
        }.take(MAX_LINES)

        // A few at a time, so one ▶ doesn't send the site a burst.
        val gate = Semaphore(PARALLEL)
        val links = targets.amap { (label, entry) ->
            gate.withPermit { attempt { withTimeoutOrNull(LINE_MS) { resolve(label, entry) } } }
        }.filterNotNull().distinctBy { it.url }
        links.forEach { link ->
            callback(
                newExtractorLink(name, "$name ${link.label}", link.url, ExtractorLinkType.M3U8) {
                    quality = link.quality
                    headers = mapOf("User-Agent" to userAgent)
                },
            )
        }
        return links.isNotEmpty()
    }

    private class Link(val label: String, val url: String, val quality: Int)

    /** The line's stream for one episode, when it is a plain playlist that answers; else null. */
    private suspend fun resolve(label: String, entry: Entry): Link? {
        val html = getPage("$mainUrl/play/${entry.play}.html").html()
        val json = Regex("""player_aaaa\s*=\s*(\{.*?\})\s*;?\s*var player_data""").find(html)?.groupValues?.get(1)
            ?: Regex("""player_aaaa\s*=\s*(\{.*?\})\s*;?\s*</script>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            ?: return null
        val player: JsonNode = mapper.readTree(json)
        // Only plain, free streams: no site encoding, no previews or paid episodes.
        if (player.path("encrypt").asInt() != 0 || player.path("trysee").asInt() != 0 || player.path("points").asInt() != 0) return null
        val url = player.path("url").asText("")
        if (!url.startsWith("http") || !url.substringBefore('?').endsWith(".m3u8", true)) return null
        val response = app.get(url, headers = mapOf("User-Agent" to userAgent), timeout = 3L)
        if (!response.isSuccessful) return null
        val playlist = response.text
        if (!playlist.trimStart().startsWith("#EXTM3U")) return null
        return Link(label, url, qualityOf(playlist))
    }

    /** From the playlist's RESOLUTION; wide pictures are lower than their quality's usual height. */
    private fun qualityOf(playlist: String): Int {
        val best = Regex("""RESOLUTION=(\d+)x(\d+)""").findAll(playlist)
            .map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
            .maxByOrNull { it.first * it.second } ?: return Qualities.Unknown.value
        val (width, height) = best
        val steps = listOf(2160, 1440, 1080, 720, 480, 360)
        val lines = when {
            width < height -> width // upright short dramas
            height in steps -> height
            else -> maxOf(height, width * 9 / 16)
        }
        return steps.firstOrNull { lines >= it * 9 / 10 } ?: Qualities.Unknown.value
    }

    private class Entry(val name: String, val play: String)
    private inner class Line(val label: String, val episodes: List<Entry>) {
        /** One entry that isn't a numbered episode. */
        val single = episodes.size == 1 && !isNumber(episodeKey(episodes[0].name))
    }

    private fun isNumber(key: String) = key.isNotEmpty() && key.all { it.isDigit() }

    /** The direct lines, in the site's order; "…線路" lines go through a parser and are left out. */
    private fun parseLines(document: Document): List<Line> =
        document.select(".route-title + .episodes-route").mapNotNull { box ->
            val before: Element? = box.previousElementSibling()
            val label = if (before != null && before.hasClass("route-title")) before.ownText().trim() else ""
            if (label.contains("線路")) return@mapNotNull null
            val episodes = box.select("a.ep[href*=/play/]").mapNotNull { link ->
                val play = Regex("""/play/(\d+-\d+-\d+)\.html""").find(link.attr("href"))?.groupValues?.get(1)
                play?.let { Entry(link.text().trim(), it) }
            }
            if (episodes.isEmpty()) null else Line(label.ifBlank { "线路" }, episodes)
        }

    /**
     * The most complete line's episodes. A show numbered by date is named differently on every line, and no
     * line has them all: there, every date any line has, oldest first. 清晰雲 counts its own way and often
     * refuses, so it only decides when it is the only line.
     */
    private fun episodeList(lines: List<Line>): List<Entry> {
        fun dated(entry: Entry) = isDate(episodeKey(entry.name))
        val others = lines.filter { !it.label.contains("清晰") }.ifEmpty { lines }
        val byDate = others.count { line -> line.episodes.count { dated(it) } * 2 > line.episodes.size } * 2 > others.size
        if (!byDate) return lines.maxByOrNull { it.episodes.size }!!.episodes
        val all = others.flatMap { it.episodes }.distinctBy { episodeKey(it.name) }
        return all.filterNot { dated(it) } + all.filter { dated(it) }.sortedBy { episodeKey(it.name) }
    }

    private fun isDate(key: String) = key.length == 8 && key.startsWith("20") && isNumber(key)

    /** "20240107", "第20240107期", "第 1689 集 20260706期", "E721.240929" -> the date, as 20240107. */
    private fun dateKey(text: String): String? {
        val m = DATE.find(text) ?: SHORT_DATE.find(text) ?: return null
        val (year, month, day) = m.destructured
        return (if (year.length == 2) "20$year" else year) + month + day
    }

    /** "第01集", "第 1 集", "第 1 集（第 1 季 第 1 集）" and "01" are the same episode. */
    private fun episodeKey(name: String): String {
        dateKey(name.trim())?.let { return it }
        val text = name.replace(Regex("""\s+"""), "")
        return Regex("""^(?:第|EP)?0*(\d+)[集話话期回]?(?:（第\d+季第\d+集）)?$""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1) ?: text
    }

    private fun episodeName(name: String): String {
        val key = episodeKey(name)
        if (isDate(key)) return "${key.take(4)}-${key.substring(4, 6)}-${key.substring(6)}"
        return if (key.length < 5 && isNumber(key)) "第 $key 集" else name.trim()
    }

    // ---- Shared bits ----

    private fun genreId(href: String): String? = Regex("""/genre/(\d+)\.html""").find(href)?.groupValues?.get(1)

    private fun typeOf(id: String): TvType = when (id) {
        "1", in FILM_SUBTYPES -> TvType.Movie
        "4" -> TvType.Anime
        "22" -> TvType.Documentary
        else -> TvType.TvSeries
    }

    /** The posters on a list page, or the rows of the ranking page, without explicit titles. */
    private fun Element.cards(type: TvType): List<SearchResponse> =
        select("a.poster[href*=/detail/], li.top-item").mapNotNull { card ->
            val link = if (card.tagName() == "a") card else card.selectFirst("a[href*=/detail/]") ?: return@mapNotNull null
            val title = card.selectFirst(".poster__title, .top-item__title")?.text()?.trim().orEmpty()
            if (title.isEmpty() || CsCategories.isAdultTitle(title)) return@mapNotNull null
            val href = fixUrl(link.attr("href"))
            val poster = imageOf(card.selectFirst("img"))
            val badge = CsQuality.from(card.selectFirst(".poster__status, .top-item__status")?.text())
            if (type == TvType.Movie) {
                newMovieSearchResponse(title, href, type) { posterUrl = csPoster(poster); quality = badge }
            } else {
                newTvSeriesSearchResponse(title, href, type) { posterUrl = csPoster(poster); quality = badge }
            }
        }.distinctBy { it.url }

    private fun imageOf(img: Element?): String? =
        img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { fixUrl(it) }

    /** Backs off when a burst (all home rows at once) gets "too many requests". */
    private suspend fun getPage(url: String): Document {
        repeat(2) { attempt ->
            val response = app.get(url, headers = pageHeaders)
            if (response.code != 429) return response.document
            delay(1500L * (attempt + 1))
        }
        return app.get(url, headers = pageHeaders).document
    }

    private suspend fun <T> attempt(block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val MAX_RECOMMENDATIONS = 16
        private const val MAX_FILM_ENTRIES = 4
        private const val MAX_LINES = 12
        private val DATE = Regex("""(?<!\d)(20\d{2})[-.]?(0[1-9]|1[0-2])[-.]?(0[1-9]|[12]\d|3[01])(?!\d)""")
        private val SHORT_DATE = Regex("""^(?:E\d+\.)?(\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\d|3[01])P?$""", RegexOption.IGNORE_CASE)
        private const val PARALLEL = 4
        private const val LINE_MS = 12_000L
        private const val LISTED_MS = 12 * 60 * 60 * 1000L
        private const val RETRY_MS = 30 * 60 * 1000L
        private const val MAX_OPENED = 3000

        private val FILM_SUBTYPES = setOf("6", "7", "8", "9", "10", "11", "12", "24")
        private val SERIES_SUBTYPES = setOf("13", "14", "15", "16", "20", "21", "22", "31")

        /** The pages [GimyProvider.findTitles] looks through, and the type their cards have. */
        private val LISTED_PAGES: List<Pair<String, String>> = run {
            val ids = listOf("2", "1", "4", "29", "34", "38") + SERIES_SUBTYPES + FILM_SUBTYPES
            // Subtypes before their broad parent, so a documentary or a film keeps its own type.
            val ordered = ids.drop(6) + ids.take(6)
            listOf("/label/top.html" to "2") +
                ordered.map { "/genre/$it.html" to it } +
                ordered.map { "/explore/$it--hits---------.html" to it }
        }
    }
}
