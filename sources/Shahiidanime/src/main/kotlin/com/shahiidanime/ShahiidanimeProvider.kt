package com.shahiidanime

import com.csasian.shared.CsMore
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * شاهد أنمي Shahiid Anime (shahiid-anime.net): anime with Arabic subtitles or dubs. A WordPress theme with its own
 * post types: /series/ and /seriesDubbed/ (a show), /seasons/ and /seasonsDubbed/ (a season, listing its episodes 20
 * a page through `?epp=N`), /episodes/ and /episodesDubbed/ (an episode), and /anime/ (a film).
 *
 * A show's page redirects to `/seasons/?serie=<id>`, which lists its seasons as cards; a show with one season goes
 * straight to that season's page. An episode page names its servers (`a.buttosn[data-server-id]`), and the site's own
 * `admin-ajax.php?action=codecanal_ajax_request` hands back each one's player iframe (no token). A film page carries
 * the iframes inline (`data-frameserver`). ok.ru and Sendvid are read here (their pages name open MP4/HLS files);
 * the rest (Videa, Dood, Voe, Mp4upload …) go to the app's extractors and Google Drive to its direct download. Megamax/Leech (share4max, megamax.me) are left out: Leech
 * answers "something went wrong" even in a browser, and the Megamax page builds its mirrors in a scrambled blob page.
 * MEGA (end-to-end encrypted) is left out too.
 */
class ShahiidanimeProvider : MainAPI() {
    override var mainUrl = "https://shahiid-anime.net"
    override var name = "شاهد أنمي Shahiid Anime"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val headers = mapOf("User-Agent" to UA)
    private val mapper = com.fasterxml.jackson.databind.ObjectMapper()

    /** The site's menu, by its own names. */
    override val mainPage = mainPageOf(
        "series" to "قائمة الأنمي",
        "anime" to "أفلام الأنمي",
        "seriesDubbed" to "الأنميات المدبلجة",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}/" else "$mainUrl/${request.data}/page/$page/"
        val doc = runCatching { app.get(url, headers = headers).document }.getOrNull()
        val items = doc?.let { cards(it) }.orEmpty()
        val more = doc != null && items.isNotEmpty() && hasPage(doc, page + 1)
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, more))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = if (page <= 1) "$mainUrl/?s=$q" else "$mainUrl/page/$page/?s=$q"
        val doc = runCatching { app.get(url, headers = headers).document }.getOrNull() ?: return newSearchResponseList(emptyList(), false)
        val items = cards(doc)
        return newSearchResponseList(items, items.isNotEmpty() && hasPage(doc, page + 1))
    }

    private fun hasPage(doc: Document, page: Int): Boolean =
        doc.select("a[href*=/page/$page/]").isNotEmpty()

    /** The poster cards of a list page: shows, seasons and films (episode cards are skipped). */
    private fun cards(doc: Document): List<SearchResponse> = doc.select(".one-poster").mapNotNull { card ->
        val a = card.selectFirst("h2 a[href]") ?: card.selectFirst("a[href]") ?: return@mapNotNull null
        val href = a.absUrl("href").ifBlank { return@mapNotNull null }
        val kind = kindOf(href) ?: return@mapNotNull null
        val title = a.text().trim().ifBlank { card.selectFirst("img")?.attr("alt")?.trim().orEmpty() }.ifBlank { return@mapNotNull null }
        val poster = card.selectFirst("img")?.let { img: Element -> poster(img) }
        if (kind == Kind.FILM) newMovieSearchResponse(title, href, TvType.AnimeMovie) { posterUrl = poster }
        else newAnimeSearchResponse(title, href, TvType.Anime) { posterUrl = poster }
    }.distinctBy { it.url }

    private enum class Kind { FILM, SHOW }

    private fun kindOf(url: String): Kind? {
        val path = url.removePrefix(mainUrl)
        return when {
            path.startsWith("/anime/") && path.length > "/anime/".length -> Kind.FILM
            path.startsWith("/series/") || path.startsWith("/seriesDubbed/") ||
                path.startsWith("/seasons/") || path.startsWith("/seasonsDubbed/") -> Kind.SHOW
            else -> null
        }
    }

    /** An image's full-size file (WordPress adds -200x283 etc. for the small copies). */
    private fun poster(img: Element): String? {
        val src = img.absUrl("data-src").ifBlank { img.absUrl("src") }.ifBlank { return null }
        return src.replace(Regex("""-\d+x\d+(\.\w+)$"""), "$1")
    }

    override suspend fun load(url: String): LoadResponse? {
        CsMore.load(this, url)?.let { return it }
        val doc = app.get(url, headers = headers).document
        val title = doc.selectFirst(".head-s-movie-cntn h1, h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim() ?: return null

        if (kindOf(url) == Kind.FILM) {
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, url) { info(doc, this) }
        }

        // A show's page lists its seasons; a one-season show (or a season link) is the season page itself.
        val seasonLinks = doc.select(".one-poster h2 a[href]").map { it.absUrl("href") }
            .filter { it.contains("/seasons/") || it.contains("/seasonsDubbed/") }.distinct()
        val episodes = if (seasonLinks.isEmpty()) {
            seasonEpisodes(doc, 1, url)
        } else coroutineScope {
            seasonLinks.mapIndexed { i, link ->
                async { runCatching { seasonEpisodes(app.get(link, headers = headers).document, i + 1, link) }.getOrDefault(emptyList()) }
            }.awaitAll().flatten()
        }
        // The show's details: from this page, or (for a season list, which has none) from its first season.
        val details = if (seasonLinks.isEmpty() || doc.selectFirst(".head-s-story") != null) doc
            else runCatching { app.get(seasonLinks.first(), headers = headers).document }.getOrNull() ?: doc
        val name = title.removePrefix("مواسم ").trim()
        return newAnimeLoadResponse(name, url, TvType.Anime) {
            info(details, this)
            if (posterUrl == null) posterUrl = doc.selectFirst(".one-poster img")?.let { img: Element -> poster(img) }
            addEpisodes(if (url.contains("Dubbed")) DubStatus.Dubbed else DubStatus.Subbed, episodes)
        }
    }

    private fun info(doc: Document, into: LoadResponse) {
        // The page's own poster (the first image on the page is the site-wide header picture).
        into.posterUrl = doc.selectFirst(".head-s-movie-thumb img")?.let { img: Element -> poster(img) }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        // The story, without the site's "… مترجم كامل" and "مشاهدة … أون لاين" lines around it.
        val lines = doc.select(".head-s-story div[dir]").map { it.text().trim() }
            .ifEmpty { doc.select(".head-s-story p").map { it.text().trim() } }
        into.plot = lines.filter { it.isNotEmpty() && !it.startsWith("مشاهدة ") && !it.endsWith(" كامل") }
            .distinct().joinToString("\n").ifBlank { null }
        into.tags = doc.select(".head-s-meta-ctas a").map { it.text().trim() }.filter { it.isNotEmpty() }
        into.year = doc.selectFirst("a[href*=_years/]")?.text()?.trim()?.toIntOrNull()
    }

    /** A season's episodes, over its pages (`?epp=2` …). */
    private suspend fun seasonEpisodes(first: Document, season: Int, firstUrl: String): List<Episode> {
        val found = LinkedHashMap<String, String>()
        var doc: Document? = first
        var pages = 0
        var url = firstUrl
        while (doc != null && pages < MAX_PAGES) {
            doc.select("a[href*=/episodes/], a[href*=/episodesDubbed/]").forEach { a ->
                val href = a.absUrl("href").substringBefore('#')
                if (href.isBlank() || href.contains("/feed/") || href.endsWith("/episodes/") || href.endsWith("/episodesDubbed/")) return@forEach
                val text = a.text().trim()
                val old = found[href]
                if (old == null || (!old.contains("الحلقة") && text.contains("الحلقة"))) found[href] = text
            }
            pages++
            val next = doc.selectFirst("#pagination a.next-page")?.absUrl("href")?.takeIf { it.isNotBlank() && it != url } ?: break
            url = next
            doc = runCatching { app.get(next, headers = headers).document }.getOrNull()
        }
        return found.map { (href, text) ->
            val number = Regex("""الحلقة\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""-ep-(\d+)/?$""").find(href)?.groupValues?.get(1)?.toIntOrNull()
            val special = number == null || text.contains("الخاصة") || text.contains("خاصة")
            newEpisode(href) {
                this.season = season
                if (!special) episode = number
                name = if (!special) "الحلقة $number" else text.removePrefix("أنمي ").ifBlank { "حلقة خاصة" }
            }
        }.sortedWith(compareBy({ it.episode == null }, { it.episode ?: 0 }))
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val page = data.substringBefore('#')
        val doc = app.get(page, headers = headers).document
        val players = LinkedHashSet<String>()
        // Films: the iframes are on the page.
        doc.select("[data-frameserver]").forEach { el -> iframeSrc(el.attr("data-frameserver"))?.let { players.add(it) } }
        doc.select("#services-cntn-ajax iframe").forEach { el -> fix(el.attr("src"))?.let { players.add(it) } }
        // Episodes: one call per server button.
        val buttons = doc.select("a.buttosn[data-server-id]")
        val answers = coroutineScope {
            buttons.map { b ->
                async {
                    val post = b.attr("data-post")
                    val id = b.attr("data-server-id")
                    val serv = b.attr("data-serv").ifBlank { "_server_movie_$id" }
                    val film = b.attr("data-is_film")
                    runCatching {
                        app.get(
                            "$mainUrl/wp-admin/admin-ajax.php?action=codecanal_ajax_request&post=$post&server_id=$id&is_film=$film&serv=$serv",
                            headers = headers + mapOf("Referer" to page, "X-Requested-With" to "XMLHttpRequest"),
                        ).text
                    }.getOrNull()?.let { iframeSrc(it) }
                }
            }.awaitAll()
        }
        answers.filterNotNull().forEach { players.add(it) }

        var found = false
        players.forEach { link ->
            val host = runCatching { java.net.URI(link).host.orEmpty().lowercase() }.getOrDefault("")
            when {
                SKIP.any { host.contains(it) } -> Unit
                host.contains("google.com") -> {
                    val id = Regex("""/file/d/([\w-]+)""").find(link)?.groupValues?.get(1)
                        ?: Regex("""[?&]id=([\w-]+)""").find(link)?.groupValues?.get(1)
                    if (id != null) {
                        callback(newExtractorLink(name, "Google Drive", "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t", ExtractorLinkType.VIDEO) {
                            quality = 1080
                        })
                        found = true
                    }
                }
                host.contains("ok.ru") -> {
                    val own = runCatching { okru(link.substringBefore('?'), callback) }.getOrDefault(false)
                    if (own) found = true
                    else if (runCatching { loadExtractor(link.substringBefore('?'), "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)) found = true
                }
                host.contains("sendvid.com") -> {
                    val own = runCatching { sendvid(link, callback) }.getOrDefault(false)
                    if (own) found = true
                    else if (runCatching { loadExtractor(link, "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)) found = true
                }
                else -> {
                    if (runCatching { loadExtractor(link, "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)) found = true
                }
            }
        }
        return found
    }

    /**
     * ok.ru's player page: its `data-options` JSON names the files (`flashvars.metadata.videos`, open MP4 per
     * quality) and an HLS playlist (`ondemandHls`). ok.ru now gives `metadata` as an object rather than a string,
     * which the app's own ok.ru extractor doesn't read yet. Copyright-blocked videos have no list.
     */
    private suspend fun okru(embed: String, callback: (ExtractorLink) -> Unit): Boolean {
        val okHeaders = mapOf("User-Agent" to OK_UA, "Referer" to "https://ok.ru/")
        val page = app.get(embed, headers = okHeaders).document
        val raw = page.selectFirst("[data-options]")?.attr("data-options") ?: return false
        val options = mapper.readTree(raw)
        val meta = options.path("flashvars").path("metadata").let { if (it.isTextual) mapper.readTree(it.asText()) else it }
        var any = false
        meta.path("videos").forEach { v ->
            val url = v.path("url").asText("").takeIf { it.startsWith("http") } ?: return@forEach
            val label = v.path("name").asText("")
            val quality = OK_QUALITY[label.lowercase()] ?: return@forEach
            callback(newExtractorLink("Okru", "Okru ${quality}p", url, ExtractorLinkType.VIDEO) {
                referer = "https://ok.ru/"; this.quality = quality; headers = mapOf("User-Agent" to OK_UA)
            })
            any = true
        }
        meta.path("ondemandHls").asText("").takeIf { it.startsWith("http") }?.let { hls ->
            callback(newExtractorLink("Okru", "Okru HLS", hls, ExtractorLinkType.M3U8) {
                referer = "https://ok.ru/"; headers = mapOf("User-Agent" to OK_UA)
            })
            any = true
        }
        return any
    }

    /** Sendvid's player page names its open MP4 (`og:video` / `<source>`). */
    private suspend fun sendvid(embed: String, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(embed, headers = headers).document
        val file = doc.selectFirst("meta[property=og:video:secure_url], meta[property=og:video]")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst("video source[src]")?.absUrl("src")?.takeIf { it.startsWith("http") }
            ?: return false
        callback(newExtractorLink("Sendvid", "Sendvid", file, ExtractorLinkType.VIDEO) { referer = "https://sendvid.com/" })
        return true
    }

    /** The src of the first iframe in a bit of HTML (the site writes both SRC= and src=). */
    private fun iframeSrc(html: String): String? {
        val raw = Regex("""<iframe[^>]*?\ssrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: return null
        return fix(org.jsoup.parser.Parser.unescapeEntities(raw, true))
    }

    private fun fix(src: String): String? {
        val s = src.trim()
        return when {
            s.startsWith("//") -> "https:$s"
            s.startsWith("http") -> s
            else -> null
        }
    }

    private companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
        const val MAX_PAGES = 80
        val SKIP = listOf("share4max", "megamax", "mega.nz")
        const val OK_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
        val OK_QUALITY = mapOf("mobile" to 144, "lowest" to 240, "low" to 360, "sd" to 480, "hd" to 720, "full" to 1080, "quad" to 1440, "ultra" to 2160)
    }
}
