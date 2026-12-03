package com.uhdmovies

import com.csasian.mod.ModFiles
import com.csasian.shared.CsBackup
import com.csasian.shared.CsCategories
import com.csasian.shared.CsSearch
import com.csasian.shared.csPoster
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.net.URLEncoder

/**
 * UHDMovies (uhdmovies.ceo; current address on modlist.in) is a WordPress download site of the
 * MoviesMod family:
 *  - lists:  /{category}/ and /{category}/page/{n}/, cards are `article.gridlove-post`
 *  - search: /search/{q} (paged /search/{q}/page/{n}/)
 *  - a post lists its files in order: a file name with its size ("Hope (2026) 1080p AMZN WEB-DL …
 *    x264 [ 9.5 GB ]"), then its "Download (G-Drive)" gate link. Series list a group per season and
 *    quality ("Dalliance.S01E01.1080p … [ 882 MB ]") followed by "Episode 1", "Episode 2", … gate links.
 *    The description also has gate links ("1080p x264 UHD", "4k HDR", …) that are not files: only
 *    links after a file name count.
 *  - gate links → driveseed files: see sources/_mod-common/ModFiles.kt.
 *
 * Many files are 4K HDR / Dolby Vision HEVC, often 20 GB+, that many TVs can't play: links are
 * ranked plain 1080p x264 first, then 10-bit HEVC, 4K last.
 */
class UhdmoviesProvider : MainAPI() {
    override var mainUrl = "https://uhdmovies.ceo"
    override var name = "UHDMovies CS"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val pageHeaders get() = mapOf("User-Agent" to ModFiles.USER_AGENT, "Referer" to "$mainUrl/")

    // Rows named as the site's own categories name them (newest first).
    override val mainPage = mainPageOf(
        "movies" to "Movies",
        "tv-series" to "TV Series",
        "web-series" to "WeB Series",
        "2160p-hevc" to "2160p HEVC",
        "4k-hdr" to "4K HDR",
        "1080p-10bit" to "1080p 10Bit",
        "movies/dual-audio-movies" to "Dual Audio Movies",
        "movies/english-movies" to "English Movies",
        "imax" to "IMAX",
        "anime" to "Anime",
        "amazon-prime" to "Amazon Prime",
    )

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        com.csasian.shared.CsMore.wrap(this, request, page, rowPage(page, request))

    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = "$mainUrl/${request.data}/"
        val document = app.get(if (page <= 1) base else "${base}page/$page/", headers = pageHeaders).document
        val items = cards(document, if (request.data == "anime") TvType.Anime else null)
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
            val document = app.get(if (p <= 1) "$mainUrl/search/$term" else "$mainUrl/search/$term/page/$p/", headers = pageHeaders).document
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
        val heading = document.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Title not found")
        val title = cleanTitle(heading)
        val year = YEAR_IN_PARENS.find(heading)?.groupValues?.get(1)?.toIntOrNull()
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
        val tags = document.select("a[rel~=tag], .entry-category a").map { it.text().trim() }
            .filter { it.isNotBlank() && !CsCategories.isAdult(it) }.distinct().take(12)
        val audio = Regex("""\{([^}]+)\}""").find(heading)?.groupValues?.get(1)
        val plot = audio?.let { "Audio: ${it.replace("-", ", ")}" }

        val files = files(document)
        if (files.isEmpty()) throw ErrorLoadingException("No download files on this page")
        if (files.none { it.episode != null }) {
            return newMovieLoadResponse(title, detailUrl, TvType.Movie, detailUrl) {
                posterUrl = csPoster(poster)
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
        val numbers = files.mapNotNull { f -> f.episode?.let { (f.season ?: 1) to it } }.distinct()
            .sortedWith(compareBy({ it.first }, { it.second }))
        val type = if (tags.any { it.equals("Anime", true) }) TvType.Anime else TvType.TvSeries
        val episodes = numbers.map { (season, episode) ->
            newEpisode("$detailUrl#s=$season&e=$episode") {
                this.name = "Episode $episode"
                this.season = season
                this.episode = episode
            }
        }
        return newTvSeriesLoadResponse(title, detailUrl, type, episodes) {
            posterUrl = csPoster(poster)
            this.plot = plot
            this.year = year
            this.tags = tags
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
        val wanted = files(document).filter { f ->
            if (episode == null) f.episode == null else f.episode == episode && (f.season ?: 1) == (season ?: 1)
        }.distinctBy { it.gate }
        if (wanted.isEmpty()) return false

        val resolved = coroutineScope {
            wanted.map { f -> async { f to (withTimeoutOrNull(FILE_TIMEOUT_MS) { ModFiles.streams(f.gate, episode) } ?: emptyList()) } }.awaitAll()
        }
        var any = false
        resolved.sortedWith(compareBy({ it.first.rank }, { -it.first.height })).forEach { (f, streams) ->
            streams.forEach { s ->
                any = true
                callback(
                    newExtractorLink(name, "$name ${f.label} · ${s.server}", s.url, ExtractorLinkType.VIDEO) {
                        // 4K / HDR / Dolby Vision last when the app picks the "best" link (as 4KHDHub does):
                        // the label still says what it is.
                        quality = when {
                            f.rank == 2 -> Qualities.P144.value
                            f.height > 0 -> f.height
                            else -> Qualities.Unknown.value
                        }
                        headers = mapOf("User-Agent" to ModFiles.USER_AGENT)
                    },
                )
            }
        }
        return any
    }

    // ---------------------------------------------------------------- page parsing

    /** One file (or one episode of a season group): what it is and its gate link. */
    private data class FileLink(
        val label: String,
        val gate: String,
        val season: Int?,
        val episode: Int?,
        val height: Int,
        /** 0 plain x264, 1 10-bit / HEVC, 2 4K / HDR / Dolby Vision (many TVs can't play these). */
        val rank: Int,
    )

    /**
     * The post's files, in page order: each gate link belongs to the file name (with its size) written
     * just before it; links with no file name before them (the description's) are left out.
     */
    private fun files(document: Document): List<FileLink> {
        val content = document.selectFirst(".entry-content") ?: return emptyList()
        val out = ArrayList<FileLink>()
        val text = StringBuilder()
        var group: String? = null // the last file name seen (a season group keeps it for every episode)
        fun visit(node: Node) {
            when (node) {
                is TextNode -> text.append(node.text()).append(' ')
                is Element -> {
                    val href = node.attr("href")
                    if (node.tagName() == "a" && GATE.containsMatchIn(href)) {
                        // The last line (block) with a size in it is the file name.
                        // (the size may sit on its own line under the name: then both lines).
                        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                        val at = lines.indexOfLast { SIZE.containsMatchIn(it) }
                        if (at >= 0) group = if (lines[at].replace(SIZE, "").isBlank() && at > 0) "${lines[at - 1]} ${lines[at]}" else lines[at]
                        text.setLength(0)
                        val anchor = node.text().trim()
                        val name = group
                        val episode = EPISODE.find(anchor)?.groupValues?.get(1)?.toIntOrNull()
                        if (name != null && (episode != null || anchor.contains("Download", true) || anchor.contains("Drive", true))) {
                            out += fileLink(name, href.trim(), episode)
                        }
                        return
                    }
                    val block = node.tagName() in BLOCKS
                    if (block) text.append('\n')
                    node.childNodes().forEach { visit(it) }
                    if (block) text.append('\n')
                }
            }
        }
        content.childNodes().forEach { visit(it) }
        return out
    }

    private fun fileLink(name: String, gate: String, episode: Int?): FileLink {
        val height = Regex("""(2160|1080|720|480)p""", RegexOption.IGNORE_CASE).find(name)?.groupValues?.get(1)?.toIntOrNull()
            ?: if (Regex("""\b4K\b""", RegexOption.IGNORE_CASE).containsMatchIn(name)) 2160 else 0
        val rank = when {
            height >= 2160 || Regex("""(?i)\bHDR|DoVi|Dolby.?Vision|\bDV\b|remux""").containsMatchIn(name) -> 2
            Regex("""(?i)10.?bit|HEVC|x265|H\.?265""").containsMatchIn(name) -> 1
            else -> 0
        }
        val season = Regex("""(?i)S(\d{1,2})E\d{1,3}|Season\s*(\d{1,2})""").find(name)?.let { m ->
            (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull()
        }
        val size = Regex("""\[\s*([\d.]+\s*(?:GB|MB))\s*\]""", RegexOption.IGNORE_CASE).find(name)?.groupValues?.get(1)?.replace(" ", "")
        val codec = when {
            Regex("""(?i)x265|HEVC|H\.?265""").containsMatchIn(name) -> "HEVC"
            Regex("""(?i)x264|H\.?264|AVC""").containsMatchIn(name) -> "x264"
            else -> null
        }
        val extra = listOfNotNull(
            "10bit".takeIf { Regex("""(?i)10.?bit""").containsMatchIn(name) },
            "HDR".takeIf { Regex("""(?i)\bHDR""").containsMatchIn(name) },
            "DV".takeIf { Regex("""(?i)DoVi|Dolby.?Vision""").containsMatchIn(name) },
            "60fps".takeIf { Regex("""(?i)60\s?fps""").containsMatchIn(name) },
        )
        val label = listOfNotNull(if (height > 0) "${height}p" else null, codec, *extra.toTypedArray(), size?.let { "[$it]" })
            .joinToString(" ").ifBlank { name.take(40) }
        return FileLink(label, gate, season, if (episode != null) episode else null, height, rank)
    }

    private fun cards(document: Document, hint: TvType?): List<SearchResponse> =
        document.select("article").mapNotNull { it.toResult(hint) }.distinctBy { it.url }

    private fun Element.toResult(hint: TvType?): SearchResponse? {
        val a = selectFirst(".entry-image a[href], h2 a[href], a[href][title]") ?: return null
        val url = a.attr("href").trim().takeIf { it.startsWith(mainUrl) } ?: return null
        val full = a.attr("title").ifBlank { selectFirst("h2")?.text().orEmpty() }.trim()
        if (full.isBlank() || CsCategories.isAdultTitle(full)) return null
        val img: Element? = selectFirst("img")
        val poster: String? = img?.attr("data-src")?.ifBlank { img.attr("src") }?.takeIf { it.isNotBlank() }
        val year = YEAR_IN_PARENS.find(full)?.groupValues?.get(1)?.toIntOrNull()
        val quality = when {
            full.contains("2160p") || full.contains("4K", true) -> SearchQuality.FourK
            full.contains("1080p") || full.contains("720p") -> SearchQuality.HD
            else -> null
        }
        val series = Regex("""(?i)\bSeason\b|\bS\d{2}\b|Complete Series|TV Series""").containsMatchIn(full) ||
            className().contains("category-tv-series") || className().contains("category-tv-shows")
        return if (series) {
            newTvSeriesSearchResponse(cleanTitle(full), url, hint ?: TvType.TvSeries) { posterUrl = csPoster(poster); this.year = year; this.quality = quality }
        } else {
            newMovieSearchResponse(cleanTitle(full), url, TvType.Movie) { posterUrl = csPoster(poster); this.year = year; this.quality = quality }
        }
    }

    /** "Download Dalliance (2026) (Season 01) Dual Audio {…} 1080p …" → "Dalliance (2026) (Season 01)". */
    private fun cleanTitle(full: String): String {
        val t = full.removePrefix("Download ").trim()
        TITLE_END.find(t)?.let { return it.value.trim() }
        return t.split(Regex("""\s+(?:Dual Audio|Multi Audio|\{|\[|WEB|Web-DL|BluRay|HDRip|2160p|1080p|720p|4K)""", RegexOption.IGNORE_CASE))
            .first().trim().ifBlank { t }
    }

    private fun hasNextPage(document: Document, page: Int): Boolean =
        document.select("a[href]").any { it.attr("href").contains("/page/${page + 1}/") }

    companion object {
        private const val FILE_TIMEOUT_MS = 30_000L
        private val GATE = Regex("""[?&]sid=""")
        private val EPISODE = Regex("""Episode\s*(\d+)""", RegexOption.IGNORE_CASE)
        /** The size that ends a file name: "Hope (2026) 1080p … x264 [ 9.5 GB ]". */
        private val SIZE = Regex("""\[\s*[\d.]+\s*(?:GB|MB)\s*\]""", RegexOption.IGNORE_CASE)
        private val BLOCKS = setOf("p", "div", "h1", "h2", "h3", "h4", "h5", "br", "li")
        private val YEAR_IN_PARENS = Regex("""\(((?:19|20)\d{2})\)""")
        private val TITLE_END = Regex("""^.*?\((?:19|20)\d{2}\)(?:\s*\((?:Season|S)\s*[^)]*\))?""", RegexOption.IGNORE_CASE)
    }
}
