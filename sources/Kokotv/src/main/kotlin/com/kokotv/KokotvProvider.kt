package com.kokotv

import com.csasian.shared.csPoster
import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
import com.csasian.shared.CsMore
import com.csasian.shared.CsScript
import com.csasian.shared.CsSearch
import com.csasian.shared.CsTmdbBrowse
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * KokoTV (kokotv.me) is a WordPress site; its short dramas are on duanju.kokotv.me, the same theme.
 *  - lists:   /cat/{slug}/page/{n}/, /series/, /movies/; WordPress parameters filter and sort them
 *             (?dtyear=2024&genres=comedy&orderby=title)
 *  - search:  /page/{n}/?s={query}, also inside a category (/cat/{slug}/page/{n}/?s=)
 *  - titles:  /series/{slug}/ lists the episodes, newest first; /movies/{slug}/ plays itself
 *  - player:  admin-ajax.php answers the embed for a player option; the embed page lists the video hosts.
 *
 * Only hosts that hand guests a plain stream are used: Playvid's unsigned player (a normal HLS playlist).
 * Its signed mode, and hosts that encrypt their player data (Abyss/Hydrax, vstreamplay), are left alone.
 */
class KokotvProvider : MainAPI() {
    override var mainUrl = "https://kokotv.me"
    override var name = "KokoTV"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.Movie, TvType.TvSeries)

    private val shortsUrl = "https://duanju.kokotv.me"
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private val siteHeaders get() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
    private val mapper = ObjectMapper()

    private companion object {
        val GENRES = listOf(
            "drama" to "Drama", "comedy" to "Comedy", "romance" to "Romance", "action" to "Action",
            "action-adventure" to "Action & Adventure", "crime" to "Crime", "crime-thriller" to "Crime thriller",
            "mystery" to "Mystery", "thriller" to "Thriller", "family" to "Family", "history" to "History",
            "sci-fi-fantasy" to "Sci-Fi & Fantasy", "fantasy" to "Fantasy", "adventure" to "Adventure",
            "horror" to "Horror", "war" to "War",
        )

        /** Hosts whose player data is encrypted, that have shut down, or that aren't free to use. */
        val SKIPPED_HOSTS = listOf(
            "abyssplayer.com", "abyss.to", "hydrax.net", "vstreamplay.xyz", "vidmoly.to", "uptostream.com", "tusfiles.net",
            "vid.me", "thevideos.tv", "videokoo.com", "vidio.com",
        )

        val HAN = Regex("[${CsScript.HAN_CLASS}]")
        val DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")
        val YEAR = Regex("""\b(?:19|20)\d{2}\b""")
    }

    // ---------------------------------------------------------------- categories

    private fun sorts() = listOf(
        CsCategories.Option("date", "Newest"),
        CsCategories.Option("modified", "Last updated"),
        CsCategories.Option("title", "A-Z"),
    )

    private fun filters() = listOf(
        CsCategories.Filter("genres", "Genres", GENRES.map { (slug, label) -> CsCategories.Option(slug, label) }),
        CsCategories.Filter("dtyear", "Release year", CsBrowse.years(27)),
    )

    private fun yearOnly() = listOf(CsCategories.Filter("dtyear", "Release year", CsBrowse.years(27)))

    private val paths = mapOf(
        "hkdrama" to "$mainUrl/cat/hong-kong-drama",
        "hkvariety" to "$mainUrl/cat/hong-kong-variety-news",
        "movie" to "$mainUrl/movies",
        "cndrama" to "$mainUrl/cat/chinese-drama",
        "krdrama" to "$mainUrl/cat/korean-drama-cantonese",
        "short" to "$shortsUrl/series",
    )

    private val browse = CsBrowse(
        this, name,
        listOf(
            // Named as the site names them.
            CsBrowse.Section("hkdrama", "Hong Kong Drama", filters(), sorts(), glyph = "📺"),
            CsBrowse.Section("movie", "Movies", filters(), sorts(), glyph = "🎬"),
            CsBrowse.Section("hkvariety", "Hong Kong Variety – News", yearOnly(), sorts(), glyph = "🎤"),
            CsBrowse.Section("cndrama", "Chinese Drama [Cantonese]", filters(), sorts(), glyph = "📺"),
            CsBrowse.Section("krdrama", "Korean Drama [Cantonese]", filters(), sorts(), glyph = "📺"),
            CsBrowse.Section("short", "短剧 Short Drama", emptyList(), sorts(), english = "短剧 Short Drama"),
        ),
    ) { id, filters, query, page ->
        val path = paths[id] ?: return@CsBrowse emptyList<SearchResponse>() to false
        if (query.isNotBlank()) searchPath(path, query, page, filters) else list(path, page, filters)
    }

    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    // ---------------------------------------------------------------- home

    override val mainPage = browse.mainPage(mainPageOf(
        "featured" to "Featured titles",
        "hkdrama" to "Hong Kong Drama",
        "movie" to "Movies",
        "hkvariety" to "Hong Kong Variety – News",
        "cndrama" to "Chinese Drama [Cantonese]",
        "krdrama" to "Korean Drama [Cantonese]",
        "short" to "短剧 Short Drama",
    ))

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: CsMore.wrap(this, request, page, mainPageOwn(page, request))

    private suspend fun mainPageOwn(page: Int, request: MainPageRequest): HomePageResponse {
        val (items, hasNext) = when {
            request.data == "featured" ->
                if (page > 1) emptyList<SearchResponse>() to false
                else app.get("$mainUrl/", headers = siteHeaders).document
                    .select("#featured-titles article").mapNotNull { toCard(it) }.distinctBy { it.url } to false
            else -> paths[request.data]?.let { list(it, page, emptyMap()) } ?: (emptyList<SearchResponse>() to false)
        }
        return newHomePageResponse(request.name, items, hasNext)
    }

    /** One page of a list, newest first unless [filters] names another sort. */
    private suspend fun list(path: String, page: Int, filters: Map<String, String>): Pair<List<SearchResponse>, Boolean> {
        val document = fetchList(path, page, params(filters)) ?: return emptyList<SearchResponse>() to false
        val items = document.select("article.item[id^=post-]:not([id^=post-featured])").mapNotNull { toCard(it) }
        return items.distinctBy { it.url } to hasNext(document, page)
    }

    private fun params(filters: Map<String, String>): List<String> = listOfNotNull(
        filters["genres"]?.let { "genres=$it" },
        filters["dtyear"]?.let { "dtyear=$it" },
        when (filters[CsCategories.SORT]) {
            "title" -> "orderby=title&order=asc"
            "modified" -> "orderby=modified&order=desc"
            else -> "orderby=date&order=desc"
        },
    )

    private suspend fun fetchList(path: String, page: Int, params: List<String>): Document? {
        val url = path.trimEnd('/') + "/" + (if (page > 1) "page/$page/" else "") +
            params.joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
        val response = app.get(url, headers = siteHeaders)
        return if (response.code == 404) null else response.document // Past the last page.
    }

    private fun hasNext(document: Document, page: Int): Boolean =
        document.selectFirst(".pagination a[href*=/page/${page + 1}/]") != null

    private fun toCard(article: Element): SearchResponse? {
        val a = article.selectFirst(".data h3 a[href], .poster a[href]") ?: return null
        val year = article.select(".data span").firstNotNullOfOrNull { YEAR.find(it.text())?.value?.toIntOrNull() }
        return card(a.attr("abs:href"), a.attr("title").ifBlank { a.text() }, article.selectFirst(".poster img"), year)
    }

    private fun card(url: String, rawTitle: String, image: Element?, year: Int?): SearchResponse? {
        val title = rawTitle.trim()
        if (title.isEmpty() || CsCategories.isAdultTitle(title)) return null
        val poster = imageOf(image)
        return when {
            url.contains("/movies/") -> newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = csPoster(poster); this.year = year }
            url.contains("/series/") -> newTvSeriesSearchResponse(title, url, TvType.AsianDrama) { posterUrl = csPoster(poster); this.year = year }
            else -> null
        }
    }

    // ---------------------------------------------------------------- search

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    // Titles are "English – 繁體中文": simplified Chinese is also searched by the title's traditional
    // original, and any other language by its English title (shared/CsSearch.kt).
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> = coroutineScope {
        val originals = if (page == 1) async { originalResults(query) } else null
        val (items, hasNext) = CsSearch.withExtra(query, page, "en") { q, p -> searchOwn(q, p) }
        val more = originals?.await().orEmpty().filterNot { CsCategories.isAdultTitle(it.name) }
        (items + more).distinctBy { it.url } to hasNext
    }

    /** Results for the original titles of what TMDB lists under this Chinese title: 寻秦记 → 尋秦記. */
    private suspend fun originalResults(query: String): List<SearchResponse> {
        if (query.count { HAN.matches(it.toString()) } < 2) return emptyList()
        return withTimeoutOrNull(5_000L) {
            val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
            val wanted = norm(query)
            val titles = listOf("tv", "movie").amap { kind ->
                runCatching { CsTmdbBrowse.wecollege("search/$kind?query=$q&language=zh-CN&include_adult=false") }.getOrNull()
                    ?.path("results")?.filter { norm(titleOf(it)).startsWith(wanted) }?.map { originalOf(it) }.orEmpty()
            }.flatten().filter { HAN.containsMatchIn(it) && norm(it) != wanted }.distinctBy { norm(it) }.take(3)
            titles.amap { title -> runCatching { searchOwn(title, 1).first }.getOrDefault(emptyList()) }.flatten()
        }.orEmpty()
    }

    private fun titleOf(item: JsonNode) = item.path("name").asText("").ifBlank { item.path("title").asText("") }

    private fun originalOf(item: JsonNode) =
        item.path("original_name").asText("").ifBlank { item.path("original_title").asText("") }

    private suspend fun searchOwn(query: String, page: Int): Pair<List<SearchResponse>, Boolean> = coroutineScope {
        val shorts = async { runCatching { searchPath(shortsUrl, query, page, emptyMap()) }.getOrNull() }
        val (items, hasNext) = searchPath(mainUrl, query, page, emptyMap())
        val more = shorts.await()
        items + more?.first.orEmpty() to (hasNext || more?.second == true)
    }

    private suspend fun searchPath(
        path: String,
        query: String,
        page: Int,
        filters: Map<String, String>,
    ): Pair<List<SearchResponse>, Boolean> {
        if (query.isBlank()) return emptyList<SearchResponse>() to false
        val extra = filters.filterKeys { it == "genres" || it == "dtyear" }.map { (k, v) -> "$k=$v" }
        val document = fetchList(path, page, listOf("s=" + URLEncoder.encode(query.trim(), "UTF-8")) + extra)
            ?: return emptyList<SearchResponse>() to false
        val items = document.select(".result-item").mapNotNull { item ->
            val a = item.selectFirst(".title a[href]") ?: return@mapNotNull null
            card(a.attr("abs:href"), a.text(), item.selectFirst("img"), item.selectFirst(".year")?.text()?.trim()?.toIntOrNull())
        }.distinctBy { it.url }
        return byTitle(items, query) to hasNext(document, page)
    }

    /** The site also matches synopses: keep titles with every word of the query, the exact ones first. */
    private fun byTitle(items: List<SearchResponse>, query: String): List<SearchResponse> {
        val words = query.split(Regex("""[^\p{L}\p{N}]+""")).map { norm(it) }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return items
        val wanted = norm(query)
        return items.filter { item -> norm(item.name).let { n -> words.all { n.contains(it) } } }
            .sortedBy { item -> if (parts(item.name).any { norm(it) == wanted }) 0 else 1 }
    }

    // ---------------------------------------------------------------- load

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    // A "分类 Categories" card opens the category page (browse.load first: it checks who is asking).
    override suspend fun load(url: String): LoadResponse =
        browse.load(url) ?: CsMore.load(this, url) ?: loadPage(url)

    private suspend fun loadPage(url: String): LoadResponse {
        var pageUrl = url
        var document = app.get(url, headers = siteHeaders).document
        if (url.contains("/episodes/")) {
            // An episode opened on its own: its series lists every episode.
            pageUrl = document.selectFirst(".pag_episodes a[href*=/series/]")?.attr("abs:href")
                ?: throw ErrorLoadingException("Series not found")
            document = app.get(pageUrl, headers = siteHeaders).document
        }
        val head = document.selectFirst("#single .sheader") ?: throw ErrorLoadingException("Title not found")
        val title = head.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { throw ErrorLoadingException("Title not found") }
        val poster = imageOf(head.selectFirst(".poster img"))
        val year = head.selectFirst(".extra .date")?.text()?.let { YEAR.find(it)?.value?.toIntOrNull() }
        val tags = head.select(".sgeneros a").map { it.text().trim().replaceFirstChar { c -> c.uppercase() } }.filter { it.isNotEmpty() }.distinct()
        val plot = document.selectFirst("#info .wp-content")?.select("p")?.joinToString("\n\n") { it.text().trim() }?.trim()?.ifBlank { null }
        val similar = document.select("#single_relacionados article").mapNotNull { item ->
            val a = item.selectFirst("a[href]") ?: return@mapNotNull null
            card(a.attr("abs:href"), item.selectFirst("img")?.attr("alt").orEmpty(), item.selectFirst("img"), null)
        }.distinctBy { it.url }

        val isMovie = pageUrl.contains("/movies/")
        val response: LoadResponse = if (isMovie) {
            newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                posterUrl = csPoster(poster)
                this.plot = plot
                this.year = year
                this.tags = tags
                recommendations = similar
            }
        } else {
            val episodes = episodes(document)
            if (episodes.isEmpty()) throw ErrorLoadingException("还没有剧集 · No episodes yet")
            newTvSeriesLoadResponse(title, pageUrl, TvType.AsianDrama, episodes) {
                posterUrl = csPoster(poster)
                this.plot = plot
                this.year = year
                this.tags = tags
                recommendations = similar
            }
        }
        // Our other sources list this title under its simplified Chinese name.
        response.name = backupTitle(title, isMovie)
        CsBackup.remember(this, response)
        response.name = title
        return response
    }

    /** The episode list, oldest first. Daily shows list dates; each year of those is a season. */
    private fun episodes(document: Document): List<Episode> {
        val links = document.select("#seasons .se-c").flatMapIndexed { i, block ->
            val season = block.selectFirst(".se-t")?.text()?.trim()?.toIntOrNull() ?: (i + 1)
            block.select("a[href*=/episodes/]").map { Triple(season, it.attr("abs:href"), it.text().trim()) }.reversed()
        }.distinctBy { it.second }
        val inYear = mutableMapOf<Int, Int>()
        return links.map { (blockSeason, href, label) ->
            val dated = DATE.matches(label)
            val number = Regex("""(?:Episode|EP|第)\s*(\d+)(?![\d-])""", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: label.toIntOrNull()
            newEpisode(href) {
                if (dated) {
                    val year = label.take(4).toInt()
                    season = year
                    episode = (inYear[year] ?: 0) + 1
                    inYear[year] = episode!!
                    name = label
                    addDate(label)
                } else {
                    season = blockSeason
                    episode = number
                    if (number == null) name = label
                }
            }
        }
    }

    /**
     * The simplified name of a "English – 繁體中文" title, from TMDB when it knows the exact Chinese
     * title; else the Chinese part as the site writes it.
     */
    private suspend fun backupTitle(title: String, movie: Boolean): String {
        val chinese = parts(title).firstOrNull { HAN.containsMatchIn(it) } ?: return title
        val kind = if (movie) "movie" else "tv"
        val query = URLEncoder.encode(chinese, "UTF-8").replace("+", "%20")
        val results: JsonNode? = withTimeoutOrNull(3_000L) {
            runCatching { CsTmdbBrowse.wecollege("search/$kind?query=$query&language=zh-CN&include_adult=false") }.getOrNull()
        }?.path("results")
        return results?.firstNotNullOfOrNull { r ->
            if (norm(originalOf(r)) != norm(chinese)) null else titleOf(r).ifBlank { null }
        } ?: chinese
    }

    /** "Back to the Past (2025) – 尋秦記" → ["Back to the Past", "尋秦記"]; brackets and years are left out. */
    private fun parts(title: String): List<String> = title
        .replace(Regex("""[\[(（【][^\])）】]*[\])）】]"""), " ")
        .split(Regex("""\s+[–—-]\s+|\s*[–—]\s*"""))
        .map { it.trim().removeSuffix("Cantonese").replace(Regex("""(?<=[${CsScript.HAN_CLASS}])\s*(?:19|20)\d{2}$"""), "").trim() }
        .filter { it.isNotEmpty() }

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
        val origin = originOf(data) ?: return false
        val document = app.get(data, headers = siteHeaders).document
        // "…-ml" options are the same videos behind another ad page (for Malaysia).
        val options = document.select("li.dooplay_player_option").map {
            Option(it.attr("data-post"), it.attr("data-type"), it.attr("data-nume"), it.selectFirst(".title")?.text().orEmpty())
        }.filter { it.post.isNotBlank() && it.nume != "trailer" && !it.type.endsWith("-ml") }.distinct()

        val count = AtomicInteger(0)
        options.amap { option ->
            runCatching {
                val embed = embedOf(origin, data, option) ?: return@amap
                hostsOf(embed, origin).amap { host ->
                    runCatching {
                        resolve(host, label(option.title), subtitleCallback) { count.incrementAndGet(); callback(it) }
                    }
                }
            }
        }
        return count.get() > 0
    }

    private data class Option(val post: String, val type: String, val nume: String, val title: String)

    /** "Chinese Sub/Cantonese Audio" → " · 粤语"; nothing when the site doesn't say. */
    private fun label(title: String): String = when {
        title.contains("Cantonese", true) || title.contains("粵") -> " · 粤语 Cantonese"
        title.contains("Mandarin", true) -> " · 国语 Mandarin"
        title.contains("Korean", true) -> " · 韩语 Korean"
        else -> ""
    }

    private suspend fun embedOf(origin: String, page: String, option: Option): String? {
        val html = app.post(
            "$origin/wp-admin/admin-ajax.php",
            headers = mapOf("User-Agent" to userAgent, "X-Requested-With" to "XMLHttpRequest"),
            referer = page,
            data = mapOf("action" to "doo_player_ajax", "post" to option.post, "nume" to option.nume, "type" to option.type),
        ).document
        return html.selectFirst("iframe[src]")?.attr("src")?.let { if (it.startsWith("//")) "https:$it" else it }
            ?.takeIf { it.startsWith("http") }
    }

    /** The video hosts in the embed's player: json_data, after four entries that aren't videos. */
    private suspend fun hostsOf(embed: String, origin: String): List<String> {
        if (!embed.contains("embed.kokotv.me")) return listOf(embed)
        val url = embed + (if (embed.contains('?')) "&" else "?") + "p=1"
        val html = app.get(url, headers = mapOf("User-Agent" to userAgent), referer = "$origin/").text
        val page = Regex("""unescape\('([^']+)'""").findAll(html).joinToString("\n") {
            runCatching { URLDecoder.decode(it.groupValues[1].replace("+", "%2B"), "UTF-8") }.getOrDefault("")
        }.ifBlank { html }
        val json = Regex("""json_data\s*=\s*(\[.*?]);""").find(page)?.groupValues?.get(1) ?: return emptyList()
        return mapper.readTree(json).drop(4).mapNotNull { decode(it.path("u").asText("")) }
            .filter { it.startsWith("http") }.distinct()
    }

    /** The player writes each host's URL as reversed base64. */
    private fun decode(value: String): String? {
        if (value.isBlank()) return null
        return runCatching {
            String(base64DecodeArray(URLDecoder.decode(value.replace("+", "%2B"), "UTF-8").reversed()), Charsets.UTF_8).trim()
        }.getOrNull()
    }

    private suspend fun resolve(
        url: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val host = Regex("""^https?://([^/:]+)""").find(url)?.groupValues?.get(1)?.lowercase() ?: return
        when {
            SKIPPED_HOSTS.any { host == it || host.endsWith(".$it") } -> return
            host == "playvid.live" -> playvid(url, label, subtitleCallback, callback)
            // Old titles' direct playlists: most of those hosts are gone, so only ones that answer.
            url.contains(".m3u8") -> {
                val ok = runCatching { app.get(url, headers = mapOf("User-Agent" to userAgent), timeout = 5L).text.trimStart().startsWith("#EXTM3U") }
                if (ok.getOrDefault(false)) callback(newExtractorLink(name, "$name$label", url, ExtractorLinkType.M3U8))
            }
            else -> loadExtractor(url, "https://embed.kokotv.me/", subtitleCallback, callback)
        }
    }

    /** Playvid's guest player has the playlist in its page, unless the video needs a signed embed. */
    private suspend fun playvid(
        url: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val origin = originOf(url) ?: return
        val id = url.substringAfter("/v/", "").substringBefore('?').substringBefore('/').ifBlank { return }
        val shell = app.get(url, headers = mapOf("User-Agent" to userAgent), referer = "https://embed.kokotv.me/").text
        if (!Regex("""signedRequired\s*=\s*false""").containsMatchIn(shell)) return
        val page = app.get("$origin/passets/$id?parent_origin=https%3A%2F%2Fembed.kokotv.me", headers = mapOf("User-Agent" to userAgent), referer = url).text
        val player = Regex("""const PLAYER = (\{.*?\});\s*\n""").find(page)?.groupValues?.get(1)?.let { mapper.readTree(it) } ?: return
        player.path("tracks").forEach { track ->
            val file = track.path("src").asText("").ifBlank { track.path("file").asText("") }
            if (file.startsWith("http")) subtitleCallback(newSubtitleFile(track.path("label").asText("").ifBlank { "中文" }, file))
        }
        player.path("sources").forEach { source ->
            val file = source.path("src").asText("")
            if (!file.startsWith("http")) return@forEach
            val hls = source.path("type").asText("").contains("mpegurl", true)
            callback(
                newExtractorLink(name, "$name$label", file, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    referer = "$origin/"
                    // Its "360p" label is wrong (the videos are 720p or 1080p), so no size is claimed.
                    quality = Qualities.Unknown.value
                    headers = mapOf("User-Agent" to userAgent)
                },
            )
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun originOf(url: String): String? = Regex("""^https?://[^/]+""").find(url)?.value

    private fun imageOf(img: Element?): String? =
        img?.let { i -> listOf("data-src", "src").map { i.attr(it).trim() }.firstOrNull { it.isNotBlank() && !it.startsWith("data:") } }
            ?.let { if (it.startsWith("//")) "https:$it" else it }
            // Search results use WordPress's 150×150 crops.
            ?.replace(Regex("""-150x150(?=\.\w+$)"""), "")
}
