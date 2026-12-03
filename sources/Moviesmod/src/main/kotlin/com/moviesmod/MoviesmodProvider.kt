package com.moviesmod

import com.csasian.mod.ModFiles
import com.csasian.shared.CsBackup
import com.csasian.shared.CsCategories
import com.csasian.shared.CsSearch
import com.csasian.shared.csPoster
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * MoviesMod (moviesmod.free; current address on modlist.in) is a WordPress download site:
 *  - lists:  /{category}/ and /{category}/page/{n}/, cards are `article.latestPost`
 *  - search: /search/{q}/ (paged /search/{q}/page/{n}/)
 *  - a post has one button per file variant, each under a heading naming it
 *    ("Download Breeder (2026) {English} 720p x264 [780MB]", "Season 1 {Hindi-English} 1080p x264 [1.1GB]"):
 *     movies → links.modpro.blog / posts.modpro.blog page with gate links per server;
 *     series → episodes.modpro.blog page listing "Episode N" with one gate link each.
 *  - gate links → driveseed files: see sources/_mod-common/ModFiles.kt.
 */
class MoviesmodProvider : MainAPI() {
    override var mainUrl = "https://moviesmod.free"
    override var name = "MoviesMod CS"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime)

    private val pageHeaders get() = mapOf("User-Agent" to ModFiles.USER_AGENT, "Referer" to "$mainUrl/")

    // Rows named as the site's own menu names them. The site's own "Latest Released" category is
    // empty, so that row is its front page (newest uploads first).
    override val mainPage = mainPageOf(
        "" to "Latest Released",
        "web-series" to "Web Series",
        "movies/hollywood" to "Hollywood",
        "dual-audio" to "Dual Audio",
        "multi-audio" to "Multi Audio",
        "asian-movies-2" to "Asian Movies",
        "language/korean" to "Korean",
        "anime" to "Anime",
        "ott/netflix" to "Netflix",
        "ott/amazon-prime-video" to "Amazon Prime Video",
        "tv-series" to "TV Series",
    )

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        com.csasian.shared.CsMore.wrap(this, request, page, rowPage(page, request))

    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}/"
        val document = app.get(if (page <= 1) base else "${base}page/$page/", headers = pageHeaders).document
        val hint = when {
            request.data.contains("anime") -> TvType.Anime
            request.data.contains("korean") || request.data.contains("asian") -> TvType.AsianDrama
            else -> null
        }
        val items = cards(document, hint)
        return newHomePageResponse(request.name, items, items.isNotEmpty() && hasNextPage(document, page))
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    // Page 1 also searches the English title when the query is in another language (shared/CsSearch.kt).
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> =
        CsSearch.withExtra(query, page, lang) { q, p ->
            if (q.isBlank()) return@withExtra emptyList<SearchResponse>() to false
            val term = URLEncoder.encode(q.trim(), "UTF-8").replace("+", "%20")
            val document = app.get(if (p <= 1) "$mainUrl/search/$term/" else "$mainUrl/search/$term/page/$p/", headers = pageHeaders).document
            val results = cards(document, null)
            results to (results.isNotEmpty() && hasNextPage(document, p))
        }

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    override suspend fun load(url: String): LoadResponse =
        com.csasian.shared.CsMore.load(this, url) ?: loadPage(url).also { CsBackup.remember(this, it) }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        loadOwnLinks(data, callback)
    }

    // ---------------------------------------------------------------- details

    private suspend fun loadPage(url: String): LoadResponse {
        val detailUrl = url.substringBefore('#')
        val document = app.get(detailUrl, headers = pageHeaders).document
        val heading = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?.substringBefore(" - MoviesMod")?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Title not found")
        val content = document.selectFirst(".entry-content, .thecontent, article") ?: document.body()
        val fullName = info(content, "Full Name")
        val title = fullName ?: cleanTitle(heading)
        val year = YEAR_IN_PARENS.find(heading)?.groupValues?.get(1)?.toIntOrNull()
            ?: info(content, "Released Year")?.let { YEAR.find(it)?.value?.toIntOrNull() }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = storyline(content)
        val language = info(content, "Language")
        val imdb = Regex("""imdb\.com/title/(tt\d+)""").find(content.html())?.groupValues?.get(1)
        val score = info(content, "IMDb Rating")?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.value?.toDoubleOrNull() }
        val tags = document.select("a[rel=tag], .thecategory a").map { it.text().trim() }
            .filter { it.isNotBlank() && !CsCategories.isAdult(it) }.distinct().take(12)
        val fullPlot = listOfNotNull(plot, language?.let { "Audio: $it" }).joinToString("\n\n").ifBlank { null }

        val buttons = variants(document)
        if (buttons.isEmpty()) throw ErrorLoadingException("No download files on this page")
        val series = buttons.any { it.url.contains("episodes.modpro") } || SEASON.containsMatchIn(heading)

        if (!series) {
            return newMovieLoadResponse(title, detailUrl, TvType.Movie, detailUrl) {
                posterUrl = csPoster(poster)
                this.plot = fullPlot
                this.year = year
                this.tags = tags
                this.score = score?.let { Score.from10(it) }
                addImdbId(imdb)
            }
        }

        // Episode numbers per season, from one variant's episode page per season (the site
        // rate-limits episodes.modpro.blog, so not every quality's page).
        val oneEach = buttons.filter { it.url.contains("episodes.modpro") }
            .groupBy { it.season ?: 1 }.map { (_, vs) -> vs.minByOrNull { if (it.height == 720 && !it.hevc) 0 else 1 }!! }
        val perVariant = coroutineScope {
            oneEach.map { v ->
                async { v.season to runCatching { episodeLinks(v.url).keys }.getOrDefault(emptySet()) }
            }.awaitAll()
        }
        val numbers = perVariant.flatMap { (season, eps) -> eps.map { (season ?: 1) to it } }.distinct()
            .sortedWith(compareBy({ it.first }, { it.second }))
        if (numbers.isEmpty()) throw ErrorLoadingException("No episodes on this page")
        val type = when {
            tags.any { it.equals("Anime", true) } -> TvType.Anime
            tags.any { it.contains("Korean", true) || it.contains("Asian", true) } -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        val episodes = numbers.map { (season, episode) ->
            newEpisode("$detailUrl#s=$season&e=$episode") {
                this.name = "Episode $episode"
                this.season = season
                this.episode = episode
            }
        }
        return newTvSeriesLoadResponse(title, detailUrl, type, episodes) {
            posterUrl = csPoster(poster)
            this.plot = fullPlot
            this.year = year
            this.tags = tags
            this.score = score?.let { Score.from10(it) }
            addImdbId(imdb)
        }
    }

    // ---------------------------------------------------------------- links

    private suspend fun loadOwnLinks(data: String, callback: (ExtractorLink) -> Unit): Boolean {
        // data = post URL (movie) or post URL#s={season}&e={episode}
        val detailUrl = data.substringBefore('#')
        val params = data.substringAfter('#', "").split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val season = params["s"]?.toIntOrNull()
        val episode = params["e"]?.toIntOrNull()
        val document = app.get(detailUrl, headers = pageHeaders).document
        val buttons = variants(document)

        // Each variant (quality / codec / size) → its first gate link for this title or episode.
        val gates: List<Pair<Variant, String>> = coroutineScope {
            buttons.map { v ->
                async {
                    runCatching {
                        if (episode != null) {
                            if (!v.url.contains("episodes.modpro") || (v.season ?: 1) != (season ?: 1)) null
                            else episodeLinks(v.url)[episode]?.let { v to it }
                        } else {
                            movieGate(v.url)?.let { v to it }
                        }
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        if (gates.isEmpty()) return false

        val resolved = coroutineScope {
            gates.map { (v, gate) -> async { v to (withTimeoutOrNull(FILE_TIMEOUT_MS) { ModFiles.streams(gate, episode) } ?: emptyList()) } }.awaitAll()
        }
        var any = false
        // Plain x264 before 10-bit HEVC (older TVs can't play HEVC), then by size, smaller first.
        resolved.sortedWith(compareBy({ if (it.first.hevc) 1 else 0 }, { -it.first.height }))
            .forEach { (v, streams) ->
                streams.forEach { s ->
                    any = true
                    callback(
                        newExtractorLink(name, "$name ${v.label} · ${s.server}", s.url, ExtractorLinkType.VIDEO) {
                            quality = if (v.height > 0) v.height else Qualities.Unknown.value
                            headers = mapOf("User-Agent" to ModFiles.USER_AGENT)
                        },
                    )
                }
            }
        return any
    }

    /** A modpro.blog page, two at a time and again after a pause when the site says "too many" (429). */
    private suspend fun modproPage(url: String): Document = modproGate.withPermit {
        var attempt = 0
        while (true) {
            val res = app.get(url, headers = pageHeaders)
            if (res.code != 429 || attempt >= 3) return@withPermit res.document
            attempt++
            kotlinx.coroutines.delay(1_500L * attempt)
        }
        @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
    }

    /** A movie's link page (links./posts.modpro.blog) → the first server's gate link. */
    private suspend fun movieGate(linkPage: String): String? {
        val doc = modproPage(linkPage)
        val anchors = doc.select(".entry-content a[href], article a[href]").ifEmpty { doc.select("a[href]") }
        return anchors.filter { a ->
            val href = a.attr("href")
            GATE.containsMatchIn(href) && !a.text().contains("comment", true) &&
                (a.text().contains("Server", true) || a.text().contains("Drive", true) || a.text().contains("Download", true))
        }.map { it.attr("href").trim() }.firstOrNull()
    }

    /** A series variant's episode page (episodes.modpro.blog) → episode number to its first gate link. */
    private suspend fun episodeLinks(page: String): Map<Int, String> {
        val doc = modproPage(page)
        val out = LinkedHashMap<Int, String>()
        for (h in doc.select("h3, h4")) {
            val n = Regex("""Episode\s*(\d+)""", RegexOption.IGNORE_CASE).find(h.text())?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (out.containsKey(n)) continue
            // The episode's links are in the heading itself or in the next paragraph(s).
            var link = h.select("a[href]").map { it.attr("href") }.firstOrNull { GATE.containsMatchIn(it) }
            var next: Element? = h.nextElementSibling()
            var steps = 0
            while (link == null && next != null && steps < 3 && !next.tagName().matches(Regex("h[1-6]"))) {
                link = next.select("a[href]").map { it.attr("href") }.firstOrNull { GATE.containsMatchIn(it) }
                next = next.nextElementSibling()
                steps++
            }
            if (link != null) out[n] = link.trim()
        }
        return out
    }

    // ---------------------------------------------------------------- page parsing

    /** One file variant of a post: its heading ("720p x264 [780MB]"), season and link page. */
    private data class Variant(val label: String, val url: String, val season: Int?, val height: Int, val hevc: Boolean)

    private fun variants(document: Document): List<Variant> {
        val out = ArrayList<Variant>()
        for (a in document.select("a.maxbutton, a[href*=modpro.blog]")) {
            val href = a.attr("href").trim()
            if (!href.contains("modpro.blog") || out.any { it.url == href }) continue
            // The heading just above the button's paragraph names the variant.
            var prev: Element? = a.closest("p, div.maxbutton-wrap")?.previousElementSibling() ?: a.parent()?.previousElementSibling()
            var steps = 0
            while (prev != null && steps < 3 && !prev.tagName().matches(Regex("h[1-6]"))) { prev = prev.previousElementSibling(); steps++ }
            val heading = prev?.takeIf { it.tagName().matches(Regex("h[1-6]")) }?.text()?.trim().orEmpty()
            if (heading.contains("zip", true) || heading.contains("pack", true) && !heading.contains("episode", true)) continue
            val height = Regex("""(2160|1080|720|480)p""").find(heading)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val hevc = heading.contains("10bit", true) || heading.contains("10 bit", true) || heading.contains("hevc", true)
            val season = SEASON.find(heading)?.groupValues?.get(1)?.toIntOrNull()
            out += Variant(shortLabel(heading, height), href, season, height, hevc)
        }
        return out
    }

    /** "Download Breeder (2026) {English} 720p x264 [780MB]" → "720p x264 [780MB]". */
    private fun shortLabel(heading: String, height: Int): String {
        if (height == 0) return heading.removePrefix("Download ").take(40)
        val from = heading.indexOf("${height}p")
        return heading.substring(from).replace(Regex("""\s+"""), " ").trim().take(40)
    }

    private fun info(content: Element, label: String): String? {
        val m = Regex("""${Regex.escape(label)}[^:<]{0,12}:\s*(?:</?(?:strong|b|span)[^>]*>\s*)*([^<]{1,160})""", RegexOption.IGNORE_CASE)
            .find(content.html()) ?: return null
        return m.groupValues[1].replace("&amp;", "&").replace("&#8211;", "–").trim().trimEnd('–', '-', ' ').ifBlank { null }
    }

    private fun storyline(content: Element): String? {
        val heads = content.select("h2, h3, h4, strong").firstOrNull { it.text().contains("Storyline", true) || it.text().contains("Plot", true) }
        var next = heads?.let { it.closest("h2, h3, h4, p") ?: it }?.nextElementSibling()
        var steps = 0
        while (next != null && steps < 3) {
            val t = next.text().trim()
            if (t.length > 40) return t
            next = next.nextElementSibling(); steps++
        }
        return null
    }

    private fun cards(document: Document, hint: TvType?): List<SearchResponse> =
        document.select("article.latestPost, article.post").mapNotNull { it.toResult(hint) }.distinctBy { it.url }

    private fun Element.toResult(hint: TvType?): SearchResponse? {
        val a = selectFirst("a[href][title]") ?: selectFirst("a[href]") ?: return null
        val url = a.attr("href").trim().takeIf { it.startsWith(mainUrl) } ?: return null
        val full = a.attr("title").ifBlank { selectFirst("h2, .title")?.text().orEmpty() }.trim()
        if (full.isBlank() || CsCategories.isAdultTitle(full)) return null
        val title = cleanTitle(full)
        val img: Element? = selectFirst("img")
        val poster: String? = img?.attr("data-src")?.ifBlank { img.attr("src") }?.takeIf { it.isNotBlank() }
        val year = YEAR_IN_PARENS.find(full)?.groupValues?.get(1)?.toIntOrNull()
        val quality = when {
            full.contains("2160p") || full.contains("4K", true) -> SearchQuality.FourK
            full.contains("1080p") || full.contains("720p") -> SearchQuality.HD
            else -> null
        }
        return if (SEASON.containsMatchIn(full)) {
            newTvSeriesSearchResponse(title, url, hint ?: TvType.TvSeries) { posterUrl = csPoster(poster); this.year = year; this.quality = quality }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = csPoster(poster); this.year = year; this.quality = quality }
        }
    }

    /** "Download Breeder (2026) (English Audio) WEB-DL …" → "Breeder (2026)"; series keep "(Season 1)". */
    private fun cleanTitle(full: String): String {
        val t = full.removePrefix("Download ").trim()
        TITLE_END.find(t)?.let { return t.substring(0, it.range.last + 1).trim() }
        return t.split(Regex("""\s+(?:Dual Audio|Multi Audio|\{|\[|WEB|Web-DL|BluRay|HDRip|480p|720p|1080p)""", RegexOption.IGNORE_CASE))
            .first().trim().ifBlank { t }
    }

    private fun hasNextPage(document: Document, page: Int): Boolean =
        document.select("a[href]").any { it.attr("href").contains("/page/${page + 1}/") }

    companion object {
        private const val FILE_TIMEOUT_MS = 30_000L
        private val modproGate = kotlinx.coroutines.sync.Semaphore(2)
        private val GATE = Regex("""[?&]sid=""")
        private val SEASON = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val YEAR = Regex("""(19|20)\d{2}""")
        private val YEAR_IN_PARENS = Regex("""\(((?:19|20)\d{2})\)""")
        private val TITLE_END = Regex("""^.*?\((?:(?:19|20)\d{2}|Season[^)]*)\)""", RegexOption.IGNORE_CASE)
    }
}
