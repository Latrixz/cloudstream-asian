package com.myasiantv

import com.csasian.shared.csPoster
import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
import com.csasian.shared.CsMore
import com.csasian.shared.CsSearch
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * MyAsianTV (myasiantv.es): a WordPress (DooPlay) site, English-subtitled, on a numbered mirror
 * (ww19.myasiantv.es) that changes; see [fetch].
 *
 *  - Archive pages (/country/thailand/, /tv/, /movies/, 36 titles with posters, newest first) ignore any
 *    filter. The A-Z list pages (/thailand-dramas/, /movie-list/) have every title on one page
 *    without posters, but with its genres, year, country and status. So filters walk the
 *    archive and keep the titles the list says match; see [walk].
 *  - Episode (and movie) pages list servers; /wp-json/dooplayer/v2/{post}/{type}/{n} gives the embed. Used:
 *    kisscloud.online, whose player asks for a plain HLS master. Encrypted players (vidbasic, vidb)
 *    and dead ones are left alone.
 */
class MyasiantvProvider : MainAPI() {
    override var mainUrl = KNOWN_HOST
    override var name = "MyAsianTV"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val mapper = ObjectMapper()

    private companion object {
        /** The mirror when this was written; it redirects to the next one when the number changes. */
        const val KNOWN_HOST = "https://ww19.myasiantv.es"

        /** Redirects through every number there has been (17 hops in 2026), so only a fallback. */
        const val ENTRY_HOST = "https://myasiantv.es"
        const val MAX_HOPS = 60

        const val PAGE_SIZE = 24
        const val LIST_TTL = 60 * 60_000L
        const val PAGE_TTL = 10 * 60_000L

        /** Servers left out: encrypted players, ones that redirect to ads, dead ones. */
        val SKIPPED_HOSTS = listOf(
            "vidbasic.top", "vidb.top", "plcool1.com", "draplay.info", "embasic.pro", "embedload.cfd", "dramacool.men",
        )

        val SITE_HOST = Regex("""^https?://(?:www\.|ww\d+\.)?myasiantv\.es""")
        val YEAR_SUFFIX = Regex("""\s*\(((?:19|20)\d{2})\)\s*$""")
        val EPISODE = Regex("""\bEpisode\s+([\d.]+)""", RegexOption.IGNORE_CASE)

        /** Left out when matching a search against titles. */
        val STOP_WORDS = setOf("the", "a", "an", "of", "and", "in", "on", "to", "my", "season")

        /** The genre filter of the site's list pages (those with more than a few titles). */
        val GENRES = listOf(
            "action" to "Action", "adventure" to "Adventure", "animation" to "Animation", "business" to "Business",
            "comedy" to "Comedy", "crime" to "Crime", "documentary" to "Documentary", "drama" to "Drama", "family" to "Family",
            "fantasy" to "Fantasy", "food" to "Food", "friendship" to "Friendship", "historical" to "Historical",
            "horror" to "Horror", "investigation" to "Investigation", "law" to "Law", "life" to "Life",
            "martial-arts" to "Martial Arts", "medical" to "Medical", "melodrama" to "Melodrama", "military" to "Military",
            "music" to "Music", "mystery" to "Mystery", "political" to "Political", "psychological" to "Psychological",
            "reality" to "Reality", "romance" to "Romance", "school" to "School", "sci-fi" to "Sci-Fi", "sitcom" to "Sitcom",
            "sports" to "Sports", "supernatural" to "Supernatural", "thriller" to "Thriller", "tokusatsu" to "Tokusatsu",
            "war" to "War", "wuxia" to "Wuxia", "youth" to "Youth",
        )

        val COUNTRIES = listOf(
            "china" to "China", "hong-kong" to "Hong Kong", "japan" to "Japan", "philippines" to "Philippines",
            "singapore" to "Singapore", "south-korea" to "South Korea", "taiwan" to "Taiwan", "thailand" to "Thailand",
            "usa" to "USA", "vietnam" to "Vietnam",
        )

        val STATUSES = listOf("complete" to "Complete", "ongoing" to "Ongoing", "upcoming" to "Upcoming")
    }

    // ---------------------------------------------------------------- site

    private val hostLock = Mutex()

    /**
     * A page of the site. The current mirror is kept in [mainUrl]: an old one redirects on to its
     * successor; when it doesn't answer at all, the successor is found from [ENTRY_HOST].
     */
    private suspend fun fetch(url: String): com.lagradost.nicehttp.NiceResponse {
        val path = url.replace(SITE_HOST, "").ifEmpty { "/" }
        val host = mainUrl
        val response = try {
            app.get(host + path, headers = headers()).takeIf { it.code < 520 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!findHost(host)) throw e
            null
        }
        if (response != null) {
            SITE_HOST.find(response.url)?.value?.let { if (it != host) mainUrl = it }
            return response
        }
        if (mainUrl == host) findHost(host)
        return app.get(mainUrl + path, headers = headers())
    }

    private fun headers() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")

    /** Follows the redirects from [ENTRY_HOST]; true when they lead somewhere else than [failed]. */
    private suspend fun findHost(failed: String): Boolean = hostLock.withLock {
        if (mainUrl != failed) return true // someone else just found it
        var at = "$ENTRY_HOST/"
        runCatching {
            repeat(MAX_HOPS) {
                val response = app.get(at, headers = mapOf("User-Agent" to userAgent), allowRedirects = false, timeout = 10L)
                val next = response.headers["location"] ?: response.headers["Location"]
                if (next == null || response.code !in 300..399) {
                    val found = SITE_HOST.find(at)?.value
                    if (response.code == 200 && found != null && found != failed) mainUrl = found
                    return mainUrl != failed
                }
                at = URI(at).resolve(next).toString()
            }
        }
        mainUrl != failed
    }

    private suspend fun page(url: String): Document? {
        val response = fetch(url)
        return if (response.code == 200) response.document else null
    }

    /** "/tv/hell-barrister-2026": the same title on any mirror. */
    private fun keyOf(url: String) = url.replace(SITE_HOST, "").substringBefore('?').trimEnd('/')

    // ---------------------------------------------------------------- categories

    /** [archive] has the posters (newest first), [list] every title with its genres, year and status. */
    private class Spec(val archive: String, val list: String, val kind: String, val pages: Int)

    private val specs = mapOf(
        "drama" to Spec("tv", "drama-list", "/tv/", 99),
        "korean" to Spec("country/south-korea", "korean-drama-new", "/tv/", 33),
        "chinese" to Spec("country/china", "chinese-dramas", "/tv/", 46),
        "japanese" to Spec("country/japan", "japanese-dramas", "/tv/", 18),
        "hongkong" to Spec("country/hong-kong", "hong-kong-dramas", "/tv/", 2),
        "thailand" to Spec("country/thailand", "thailand-dramas", "/tv/", 16),
        "taiwanese" to Spec("country/taiwan", "taiwanese-dramas", "/tv/", 4),
        "movie" to Spec("movies", "movie-list", "/movies/", 18),
        "koreanmovie" to Spec("movies", "korean-movie", "/movies/", 18),
        "chinesemovie" to Spec("movies", "chinese-movie", "/movies/", 18),
    )

    private fun filters(countries: Boolean = false): List<CsCategories.Filter> {
        fun filter(key: String, name: String, options: List<Pair<String, String>>) =
            CsCategories.Filter(key, name, options.map { (v, l) -> CsCategories.Option(v, l) })
        val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR).coerceAtLeast(2026)
        return listOfNotNull(
            filter("genre", "Genre", GENRES),
            filter("year", "Year", (thisYear downTo 2002).map { it.toString() to it.toString() }),
            if (countries) filter("country", "Country", COUNTRIES) else null,
            filter("status", "Status", STATUSES),
        )
    }

    private fun section(id: String, label: String, glyph: String, countries: Boolean = false) =
        CsBrowse.Section(id, label, filters(countries), english = label, glyph = glyph)

    // The site's own menu words, Thailand and Hong Kong first.
    private val browse = CsBrowse(
        this, name,
        listOf(
            section("thailand", "Thailand Dramas", "🇹🇭"),
            section("hongkong", "Hong Kong Dramas", "🇭🇰"),
            section("korean", "Korean Drama", "🇰🇷"),
            section("chinese", "Chinese Dramas", "🇨🇳"),
            section("japanese", "Japanese Dramas", "🇯🇵"),
            section("taiwanese", "Taiwanese Dramas", "📺"),
            section("drama", "Drama List", "📺", countries = true),
            section("movie", "Movie List", "🎬", countries = true),
            section("koreanmovie", "Korean Movie", "🎬"),
            section("chinesemovie", "Chinese Movie", "🎬"),
            CsBrowse.Section("popular", "Popular Drama", english = "Popular Drama", glyph = "🔥"),
        ),
    ) { id, filters, query, page -> categoryPage(id, filters, query, page) }

    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    private suspend fun categoryPage(
        id: String,
        filters: Map<String, String>,
        query: String,
        page: Int,
    ): Pair<List<SearchResponse>, Boolean> {
        if (id == "popular") return walk("most-popular-drama", null, "/tv/${query.trim()}", page, words(query))
        val spec = specs[id] ?: return emptyList<SearchResponse>() to false
        val genre = filters["genre"]
        val year = filters["year"]
        val country = filters["country"]
        val status = filters["status"]
        if (genre == null && year == null && country == null && status == null && query.isBlank() && spec.list !in listOf("korean-movie", "chinese-movie")) {
            return walk(spec.archive, null, spec.kind, page)
        }
        val words = words(query)
        val matches = titles(spec.list).filter { t ->
            (genre == null || genre in t.genres) && (year == null || t.year == year) &&
                (country == null || country in t.countries) && (status == null || t.status == status) &&
                (query.isBlank() || hasWords(t.name, words, query))
        }
        if (matches.isEmpty()) return emptyList<SearchResponse>() to false
        val countrySpec = if (country != null && spec.archive == "tv") "country/$country" else spec.archive
        val pages = if (countrySpec == spec.archive) spec.pages else titles(spec.list).count { country in it.countries } / 36 + 1
        // Fewer titles than archive pages: read the titles' own pages for the posters instead.
        if (matches.size <= pages) return details(matches, page)
        return walk(countrySpec, matches.map { it.key }.toSet(), "$id|$genre|$year|$country|$status|$query", page)
    }

    /** A title of an A-Z list page. */
    private class Listed(
        val key: String,
        val name: String,
        val genres: List<String>,
        val year: String?,
        val countries: List<String>,
        val status: String?,
    )

    private val lists = ConcurrentHashMap<String, Pair<Long, List<Listed>>>()
    private val listLock = Mutex()

    private suspend fun titles(list: String): List<Listed> = listLock.withLock {
        lists[list]?.let { (at, items) -> if (System.currentTimeMillis() - at < LIST_TTL) return items }
        val document = page("/$list/") ?: throw ErrorLoadingException("The site's list didn't load")
        val items = document.select("li.filter-item").mapNotNull { li ->
            val a = li.select("a[href]").firstOrNull { it.attr("href").let { h -> "/tv/" in h || "/movies/" in h } } ?: return@mapNotNull null
            val classes = li.classNames()
            fun values(prefix: String) = classes.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.filter { it.isNotBlank() }
            Listed(
                keyOf(a.attr("href")),
                a.attr("title").ifBlank { a.text() }.trim(),
                Regex(""""([^"]+)"""").findAll(li.attr("data-genre")).map { it.groupValues[1] }.toList(),
                values("year_").firstOrNull(), values("country_"), values("status_").firstOrNull(),
            )
        }.distinctBy { it.key }
        if (items.isNotEmpty()) lists[list] = System.currentTimeMillis() to items
        items
    }

    /** Cards with posters from the titles' own pages, newest first. */
    private suspend fun details(matches: List<Listed>, page: Int): Pair<List<SearchResponse>, Boolean> {
        val sorted = matches.filterNot { CsCategories.isAdultTitle(it.name) }.sortedByDescending { it.year?.toIntOrNull() ?: 0 }
        val chunk = sorted.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE)
        val cards = chunk.chunked(4).flatMap { four ->
            coroutineScope {
                four.map { t ->
                    async {
                        val poster = posters[t.key] ?: runCatching { posterOf(t.key) }
                            .getOrNull()?.also { posters[t.key] = it }
                        card(mainUrl + t.key + "/", t.name, poster)
                    }
                }.awaitAll().filterNotNull()
            }
        }
        return cards to (sorted.size > page * PAGE_SIZE)
    }

    private suspend fun posterOf(key: String): String? {
        val document = page("$key/") ?: return null
        val image: Element? = document.selectFirst(".details .img img")
        return imageOf(image)
    }

    private val posters = ConcurrentHashMap<String, String>()

    /** What has been read of an archive for one selection. */
    private class Walked(val items: LinkedHashMap<String, SearchResponse> = LinkedHashMap()) {
        val at = System.currentTimeMillis()
        val lock = Mutex()
        var next = 1
        var done = false
    }

    private val walked = ConcurrentHashMap<String, Walked>()

    /**
     * Page [page] of an archive, keeping the titles in [wanted] (null: those under [selection]'s path).
     * Archive pages are read as far as needed and remembered, so a page here is always full, none
     * repeats and the end is the archive's end.
     */
    private suspend fun walk(
        archive: String,
        wanted: Set<String>?,
        selection: String,
        page: Int,
        words: List<String> = emptyList(),
    ): Pair<List<SearchResponse>, Boolean> {
        walked.entries.removeAll { System.currentTimeMillis() - it.value.at > PAGE_TTL }
        val state = walked.getOrPut("$archive|$selection") { Walked() }
        val kind = if (wanted == null) Regex("^/[a-z]+/").find(selection)?.value else null
        state.lock.withLock {
            while (!state.done && state.items.size <= page * PAGE_SIZE) {
                // One page at first, then a few at once while looking for scattered titles.
                val ahead = if (wanted == null || state.next == 1) 1 else 3
                val pages = coroutineScope {
                    (state.next until state.next + ahead).map { n -> async { archivePage(archive, n) } }.awaitAll()
                }
                for (result in pages) {
                    state.next++
                    for (item in result.first) {
                        val key = keyOf(item.url)
                        if (wanted != null && key !in wanted) continue
                        if (kind != null && !key.startsWith(kind)) continue
                        if (words.isNotEmpty() && !hasWords(item.name, words, "")) continue
                        state.items.getOrPut(key) { item }
                    }
                    if (!result.second) {
                        state.done = true
                        break
                    }
                }
                if (wanted != null && state.items.size >= wanted.size) state.done = true
            }
            val items = state.items.values.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE)
            return items to (state.items.size > page * PAGE_SIZE)
        }
    }

    private val archivePages = ConcurrentHashMap<String, Pair<Long, Pair<List<SearchResponse>, Boolean>>>()

    /** One page of an archive or of the home page's lists, and whether another follows. */
    private suspend fun archivePage(archive: String, n: Int): Pair<List<SearchResponse>, Boolean> {
        val path = if (n > 1) "/$archive/page/$n/" else "/$archive/"
        val now = System.currentTimeMillis()
        archivePages[path]?.let { (at, result) -> if (now - at < PAGE_TTL) return result }
        // The site now and then answers 500 once.
        val document = runCatching { page(path) }.getOrNull() ?: page(path) ?: return emptyList<SearchResponse>() to false
        val result = cards(document) to hasPage(document, n + 1)
        archivePages.entries.removeAll { now - it.value.first > PAGE_TTL }
        archivePages[path] = now to result
        return result
    }

    private fun hasPage(document: Document, n: Int): Boolean =
        document.select(".pagination a[href], a.page-numbers[href]").any { it.attr("href").contains(Regex("/page/$n(?:/|\\?|$)")) }

    private fun cards(root: Element): List<SearchResponse> =
        root.select("ul.switch-block > li").mapNotNull { it.toCard() }.distinctBy { it.url }

    private fun Element.toCard(): SearchResponse? {
        val link = selectFirst("a.img[href]") ?: return null
        val href = link.attr("abs:href").ifBlank { return null }
        val image: Element? = link.selectFirst("img")
        val title = link.selectFirst(".title")?.text().orEmpty().ifBlank { image?.attr("alt").orEmpty() }.trim()
        val episode = link.selectFirst("span.ep")?.text()?.let { Regex("""EP\s*([\d.]+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
        return card(href, title, imageOf(image), episode)
    }

    private fun card(url: String, raw: String, poster: String?, episode: String? = null): SearchResponse? {
        if (raw.isBlank() || CsCategories.isAdultTitle(raw)) return null
        val (title, cardYear) = splitYear(raw)
        if (poster != null && episode == null) posters[keyOf(url)] = poster
        return if (url.contains("/movies/")) {
            newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = csPoster(poster); year = cardYear }
        } else {
            newTvSeriesSearchResponse(if (episode != null) "$title Episode $episode" else title, url, TvType.AsianDrama) {
                posterUrl = csPoster(poster)
                year = cardYear
            }
        }
    }

    // ---------------------------------------------------------------- home

    // "home|<tab>" = a tab of the home page, otherwise a section id or an archive path.
    override val mainPage = browse.mainPage(mainPageOf(
        "recently-added-drama" to "Recently Drama",
        "thailand" to "Thailand Dramas",
        "hongkong" to "Hong Kong Dramas",
        "popular" to "Popular Drama",
        "korean" to "Korean Drama",
        "chinese" to "Chinese Dramas",
        "japanese" to "Japanese Dramas",
        "taiwanese" to "Taiwanese Dramas",
        "home|2" to "Recently Movie",
        "movie" to "Movie List",
        "home|3" to "Recently Kshow",
    ))

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: CsMore.wrap(this, request, page, mainPageOwn(page, request))

    private suspend fun mainPageOwn(page: Int, request: MainPageRequest): HomePageResponse {
        val (items, hasNext) = when (val data = request.data) {
            "recently-added-drama" -> walk(data, null, "", page)
            "home|2", "home|3" -> (if (page > 1) emptyList() else homeTab(data.substringAfter('|'))) to false
            else -> categoryPage(data, emptyMap(), "", page)
        }
        return newHomePageResponse(request.name, items, hasNext)
    }

    private val homeLock = Mutex()
    private var home: Pair<Long, Document>? = null

    private suspend fun homeTab(tab: String): List<SearchResponse> {
        val document = homeLock.withLock {
            home?.takeIf { System.currentTimeMillis() - it.first < 60_000L }?.second
                ?: page("/")?.also { home = System.currentTimeMillis() to it }
        }
        val list: Element = document?.selectFirst(".content-left .tab-content.left-tab-$tab") ?: return emptyList()
        return cards(list)
    }

    // ---------------------------------------------------------------- search

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    // Page 1 also searches the English title when the query is in another language (shared/CsSearch.kt).
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> =
        CsSearch.withExtra(query, page, lang) { q, p -> searchOwn(q, p) }

    /**
     * The site's search also matches synopses, after the titles: titles with every word of the query
     * first, the exact one on top; the rest only when no title matches.
     */
    private suspend fun searchOwn(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        if (query.isBlank()) return emptyList<SearchResponse>() to false
        val path = (if (page > 1) "/page/$page/" else "/") + "?s=" + URLEncoder.encode(query.trim(), "UTF-8")
        val document = page(path) ?: return emptyList<SearchResponse>() to false
        val items = cards(document)
        val words = words(query)
        val titles = items.filter { hasWords(it.name, words, query) }.sortedBy { if (norm(it.name) == norm(query)) 0 else 1 }
        // Past the last matching title only synopsis matches follow.
        if (titles.isEmpty()) return (if (page == 1) items else emptyList()) to false
        return titles to hasPage(document, page + 1)
    }

    private fun words(query: String) =
        query.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() && it !in STOP_WORDS }

    private fun hasWords(title: String, words: List<String>, query: String): Boolean {
        val name = norm(title)
        return if (words.isEmpty()) name.contains(norm(query)) else words.all { name.contains(norm(it)) }
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    // ---------------------------------------------------------------- load

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    // A category card opens the category page (browse.load first: it checks who is asking).
    override suspend fun load(url: String): LoadResponse =
        browse.load(url) ?: CsMore.load(this, url) ?: loadPage(url).also { CsBackup.remember(this, it) }

    private suspend fun loadPage(url: String): LoadResponse {
        var showUrl = url
        var document = page(url) ?: throw ErrorLoadingException("Not found")
        if (document.selectFirst(".details .info") == null) {
            // An episode page: open its drama page, which lists every episode.
            showUrl = document.select(".watch-drama .category a[href]").map { it.attr("abs:href") }
                .lastOrNull { Regex("/(?:tv|movies)/[^/]+").containsMatchIn(it) } ?: throw ErrorLoadingException("Drama not found")
            document = page(showUrl) ?: throw ErrorLoadingException("Drama not found")
        }
        val details = document.selectFirst(".details") ?: throw ErrorLoadingException("Drama not found")
        val info = details.selectFirst(".info") ?: throw ErrorLoadingException("Drama not found")
        val (title, titleYear) = splitYear(
            info.selectFirst("h1, h2")?.text()?.trim().orEmpty().ifBlank { throw ErrorLoadingException("Drama title not found") },
        )
        val fields = info.select("p").mapNotNull { p ->
            val label = p.selectFirst("span")?.text()?.trim()?.removeSuffix(":")?.lowercase() ?: return@mapNotNull null
            val values = p.select("a").map { it.text().trim() }.ifEmpty { listOf(p.text().substringAfter(':').trim()) }
            label to values.filter { it.isNotBlank() }.distinct()
        }.toMap()
        fun first(label: String) = fields[label]?.firstOrNull()

        val poster = imageOf(details.selectFirst(".img img"))
        val synopsis = info.select("p").filter { it.selectFirst("span") == null }.map { it.text().trim() }
            .filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { null }
        val names = (fields["original name"].orEmpty() + fields["other name"].orEmpty()).distinct().filterNot { it == title }
        val plot = listOfNotNull(synopsis, names.joinToString(", ").ifBlank { null }?.let { "Also known as: $it" })
            .joinToString("\n\n").ifBlank { null }
        val year = first("released")?.let { Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull() } ?: titleYear
        val tags = (fields["genre"].orEmpty() + fields["country"].orEmpty()).distinct()
        val score = first("rating")?.substringBefore('/')?.trim()?.toDoubleOrNull()
        val status = when (first("status")?.lowercase()) {
            "ongoing", "upcoming" -> ShowStatus.Ongoing
            "complete", "completed" -> ShowStatus.Completed
            else -> null
        }
        val cast = document.select(".slider-star .item").mapNotNull { item ->
            val actor = item.selectFirst(".title")?.text()?.trim().orEmpty().ifBlank { return@mapNotNull null }
            val image: Element? = item.selectFirst("img")
            val role = image?.attr("alt")?.substringAfter("$actor is", "")?.trim()?.ifBlank { null }
            ActorData(Actor(actor, image?.attr("src")?.takeIf { it.startsWith("http") }), roleString = role)
        }
        val similar = runCatching {
            val country: Element? = info.select("a[href*='/country/']").first()
            val archive: String = country?.attr("abs:href").orEmpty()
            (if (archive.isBlank()) emptyList() else archivePage(keyOf(archive).trim('/'), 1).first)
                .filter { keyOf(it.url) != keyOf(showUrl) }.take(20)
        }.getOrDefault(emptyList())

        if (showUrl.contains("/movies/")) {
            return newMovieLoadResponse(title, showUrl, TvType.Movie, showUrl) {
                posterUrl = csPoster(poster)
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score?.let { Score.from10(it) }
                actors = cast
                recommendations = similar
            }
        }
        // Newest first on the site.
        val infos = document.select("ul.all-episode li").mapNotNull { li ->
            val a = li.selectFirst("a[href*='/ep/']") ?: return@mapNotNull null
            val href = a.attr("abs:href").ifBlank { return@mapNotNull null }
            val label = a.selectFirst(".title")?.text()?.trim().orEmpty()
            val number = EPISODE.find(label)?.groupValues?.get(1)
                ?: Regex("""-episode-(\d+)""").find(href)?.groupValues?.get(1)
            EpisodeInfo(href, label, number, li.selectFirst(".type")?.text()?.trim().equals("RAW", true))
        }.distinctBy { it.url }.reversed().sortedBy { it.number?.toDoubleOrNull() ?: Double.MAX_VALUE }
        // An ongoing show's next episode is listed early, with a "coming soon" picture for its player.
        val coming = infos.lastOrNull()?.takeIf { status == ShowStatus.Ongoing && isComing(it.url) }
        val episodes = infos.map { info ->
            newEpisode(info.url) {
                episode = info.number?.toIntOrNull()
                name = when {
                    info === coming -> listOfNotNull(info.number?.let { "Episode $it" }, "Coming soon").joinToString(" - ")
                    info.raw -> listOfNotNull(info.number?.let { "Episode $it" }, "RAW (no subtitles)").joinToString(" - ")
                    episode != null -> null
                    else -> info.number?.let { "Episode $it" } ?: info.label
                }
            }
        }
        return newTvSeriesLoadResponse(title, showUrl, TvType.AsianDrama, episodes) {
            posterUrl = csPoster(poster)
            this.plot = plot
            this.year = year
            this.tags = tags
            this.score = score?.let { Score.from10(it) }
            showStatus = status
            comingSoon = episodes.isEmpty()
            actors = cast
            recommendations = similar
        }
    }

    private suspend fun isComing(url: String): Boolean = try {
        kotlinx.coroutines.withTimeoutOrNull(4_000L) {
            page(url)?.let { it.html().contains("img/coming.jpg") && it.selectFirst(".dooplay_player_option") == null }
        } ?: false
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    private class EpisodeInfo(val url: String, val label: String, val number: String?, val raw: Boolean)

    // ---------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data) // ▶ on a category's own page opens the category page again.
        return CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
            loadOwnLinks(data, subtitleCallback, callback)
        }
    }

    private suspend fun loadOwnLinks(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(data) ?: return false
        // Each server names its host, when the site knows it.
        val embeds = document.select("li.dooplay_player_option[data-post]")
            .filter { it.attr("data-nume") != "trailer" && !namesSkipped(it) }
            .amap { runCatching { embedOf(it.attr("data-post"), it.attr("data-type"), it.attr("data-nume")) }.getOrNull() }
            .filterNotNull().distinct().filterNot { isSkipped(it) }

        val count = AtomicInteger(0)
        embeds.amap { embed ->
            val links = mutableListOf<ExtractorLink>()
            runCatching {
                if (embed.contains("://kisscloud.")) kisscloud(embed, subtitleCallback) { links.add(it) }
                else loadExtractor(embed, "$mainUrl/", subtitleCallback) { synchronized(links) { links.add(it) } }
            }
            synchronized(links) { links.toList() }.filter { works(it) }.forEach {
                count.incrementAndGet()
                callback(it)
            }
        }
        return count.get() > 0
    }

    /** A server's embed address: a url, or (shortcode type) an iframe tag. */
    private suspend fun embedOf(post: String, type: String, number: String): String? {
        val embed = mapper.readTree(fetch("/wp-json/dooplayer/v2/$post/$type/$number").text).path("embed_url").asText("").trim()
        val url = if (embed.startsWith("<")) Regex("""src\s*=\s*["']([^"']+)""", RegexOption.IGNORE_CASE).find(embed)?.groupValues?.get(1) else embed
        return url?.let { if (it.startsWith("//")) "https:$it" else it }?.takeIf { it.startsWith("http") }
    }

    private fun namesSkipped(option: Element): Boolean {
        val label: Element = option.selectFirst("direct") ?: return false
        return label.classNames().any { isSkipped("https://$it/") }
    }

    private fun isSkipped(url: String): Boolean {
        val host = Regex("""^https?://([^/:]+)""").find(url)?.groupValues?.get(1)?.lowercase() ?: return false
        return SKIPPED_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /**
     * kisscloud.online: the player asks /player/index.php for its playlist, a plain HLS master (its sound is
     * in separate audio renditions, so it's kept whole). The master's own subtitle renditions are
     * dead addresses; the working ones (WebVTT) are the player's tracks.
     */
    private suspend fun kisscloud(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val origin = Regex("""^https?://[^/]+""").find(url)?.value ?: return
        val hash = url.substringAfter("/video/", "").substringBefore('?').trim('/').ifBlank { return }
        val (html, answer) = coroutineScope {
            val page = async { runCatching { app.get(url, headers = headers()).text }.getOrDefault("") }
            val json = async {
                app.post(
                    "$origin/player/index.php?data=$hash&do=getVideo",
                    data = mapOf("hash" to hash, "r" to "$mainUrl/"),
                    headers = mapOf("User-Agent" to userAgent, "Referer" to url, "X-Requested-With" to "XMLHttpRequest"),
                ).text
            }
            page.await() to json.await()
        }
        val master = mapper.readTree(answer).path("securedLink").asText("")
        if (!master.startsWith("http")) return
        val playerHeaders = mapOf("User-Agent" to userAgent, "Referer" to url)
        val response = app.get(master, headers = playerHeaders, timeout = 10L)
        val playlist = if (response.code == 200) response.text else return
        if (!playlist.trimStart().startsWith("#EXTM3U")) return

        val script = runCatching { getAndUnpack(html) }.getOrDefault("").replace("\\/", "/")
        Regex("""\{[^{}]*"kind"\s*:\s*"captions"[^{}]*\}""").findAll(script).mapNotNull { m ->
            val track = runCatching { mapper.readTree(m.value) }.getOrNull() ?: return@mapNotNull null
            val file = track.path("file").asText("").let { if (it.startsWith("//")) "https:$it" else it }
            if (file.startsWith("http")) track.path("label").asText("").ifBlank { "English" } to file else null
        }.distinct().sortedBy { if (it.first.startsWith("English", true)) 0 else 1 }.forEach { (label, file) ->
            subtitleCallback(newSubtitleFile(label, file) { headers = mapOf("User-Agent" to userAgent, "Referer" to "$origin/") })
        }
        callback(
            newExtractorLink("KissCloud", "KissCloud", master, ExtractorLinkType.M3U8) {
                referer = url
                quality = Regex("""RESOLUTION=\d+x(\d+)""").findAll(playlist).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
                    ?: Qualities.Unknown.value
                headers = mapOf("User-Agent" to userAgent)
            },
        )
    }

    /** CloudStream's player: kisscloud's master without its dead subtitle renditions. */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = masterCleaner

    private val masterCleaner = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        val url = request.url
        if (!response.isSuccessful || !url.host.startsWith("kisscloud.") || !url.encodedPath.endsWith("/master.m3u8")) {
            return@Interceptor response
        }
        val type = response.header("Content-Type") ?: "application/vnd.apple.mpegurl"
        val text = response.body.string().lines().filterNot { it.startsWith("#EXT-X-MEDIA:TYPE=SUBTITLES") }
            .joinToString("\n") { it.replace(Regex(""",SUBTITLES="[^"]*""""), "") }
        response.newBuilder().removeHeader("Content-Length").removeHeader("Content-Encoding")
            .body(text.toByteArray(Charsets.UTF_8).toResponseBody(type.toMediaTypeOrNull())).build()
    }

    /** Whether the server answers for the link; a slow answer counts as working. */
    private suspend fun works(link: ExtractorLink): Boolean = withTimeoutOrNull(8_000L) {
        try {
            val headers = mapOf("User-Agent" to userAgent) + link.headers +
                (if (link.referer.isBlank()) emptyMap() else mapOf("Referer" to link.referer)) +
                (if (link.type == ExtractorLinkType.M3U8) emptyMap() else mapOf("Range" to "bytes=0-15"))
            val response = app.get(link.url, headers = headers, timeout = 8L)
            val ok = response.code < 400
            response.okhttpResponse.close()
            ok
        } catch (e: java.net.UnknownHostException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            true
        }
    } ?: true

    // ---------------------------------------------------------------- helpers

    /** "Love Bound (2026)" → ("Love Bound", 2026). */
    private fun splitYear(raw: String): Pair<String, Int?> {
        val m = YEAR_SUFFIX.find(raw) ?: return raw.trim() to null
        return raw.substring(0, m.range.first).trim().ifBlank { raw.trim() } to m.groupValues[1].toIntOrNull()
    }

    private fun imageOf(img: Element?): String? {
        if (img == null) return null
        return listOf("data-original", "data-src", "src").map { img.attr(it) }
            .firstOrNull { it.isNotBlank() && !it.startsWith("data:") }
            ?.let { fixUrl(it) }
    }
}
