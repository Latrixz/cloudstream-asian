package com.cdrama

import com.csasian.shared.CsMore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * سي دراما CDrama (cdrama.cc): Asian dramas, films and shows with Arabic subtitles. A WordPress site: every episode
 * is a post (wp-json/wp/v2/posts), sorted into the site's categories (الدراما الكورية, الدراما الصينية …, matched
 * here by name); a drama's episodes share a "series" term whose page (/series/<slug>/) lists them, and which the
 * episode page links in its breadcrumb. Lists show each drama once (its newest episode post stands for it).
 *
 * An episode page lists its servers (`ul.links-server li.server[data-url]`). The site's own, "CDrama", is a player
 * at cdrama.fun/videoembed/<id>?… whose /api/video/<id>?… answer names the files under cdrama.fun/uploads/ (open MP4,
 * seekable). Free visitors get 720p (hd_url), 480p (sd_url) and mq_url; 1080p (fhd_url) is for paying VIP members
 * and is never offered. Other servers (vidmoly, ok.ru, vk, videa, voe, filemoon) go to the app's extractors; MEGA
 * (end-to-end encrypted) is left out.
 */
class CdramaProvider : MainAPI() {
    override var mainUrl = "https://cdrama.cc"
    override var name = "سي دراما CDrama"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.Movie)

    private val json = ObjectMapper()
    private val headers = mapOf("User-Agent" to UA)

    /** The site's menu categories, by their names as the site shows them. */
    override val mainPage = mainPageOf(
        "الدراما الصينية" to "الدراما الصينية",
        "الدراما الكورية" to "الدراما الكورية",
        "الدراما اليابانية" to "الدراما اليابانية",
        "درامات آخرى" to "درامات آخرى",
        "ترجماتنا الحصرية" to "ترجماتنا الحصرية",
        "الأفلام الأسيوية" to "الأفلام الأسيوية",
        "البرامج الأسيوية" to "البرامج الأسيوية",
    )

    @Volatile private var categoryIds: Map<String, Int>? = null

    private suspend fun categoryId(label: String): Int? {
        val known = categoryIds ?: runCatching {
            json.readTree(app.get("$mainUrl/wp-json/wp/v2/categories?per_page=100&_fields=id,name", headers = headers).text)
                .mapNotNull { c -> c.path("name").asText("").let { org.jsoup.parser.Parser.unescapeEntities(it, false).trim() }.takeIf { it.isNotEmpty() }?.let { it to c.path("id").asInt() } }
                .toMap()
        }.getOrNull()?.also { categoryIds = it } ?: return null
        return known[label] ?: known.entries.firstOrNull { it.key.replace("أ", "ا") == label.replace("أ", "ا") }?.value
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val id = categoryId(request.data)
        val (items, more) = if (id == null) emptyList<SearchResponse>() to false else posts("categories=$id", page)
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, more))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val (items, more) = posts("search=${URLEncoder.encode(query.trim(), "UTF-8")}", page)
        return newSearchResponseList(items, more)
    }

    /** One page of posts ([filter] = a wp-json query), each drama once. */
    private suspend fun posts(filter: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val res = app.get("$mainUrl/wp-json/wp/v2/posts?$filter&per_page=$PER_PAGE&page=$page&_embed=wp:featuredmedia&_fields=id,title,link,categories,_links,_embedded", headers = headers)
        if (!res.isSuccessful) return emptyList<SearchResponse>() to false
        val list = runCatching { json.readTree(res.text) }.getOrNull()?.takeIf { it.isArray } ?: return emptyList<SearchResponse>() to false
        val movies = categoryId("الأفلام الأسيوية")
        val items = list.mapNotNull { p ->
            val title = clean(p.path("title").path("rendered").asText(""))
            val link = p.path("link").asText("").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val poster = p.path("_embedded").path("wp:featuredmedia").path(0).path("source_url").asText("").takeIf { it.startsWith("http") }
            val isMovie = movies != null && p.path("categories").any { it.asInt() == movies }
            val show = showTitle(title).ifBlank { return@mapNotNull null }
            if (isMovie) newMovieSearchResponse(show, link, TvType.Movie) { posterUrl = poster }
            else newTvSeriesSearchResponse(show, link, TvType.AsianDrama) { posterUrl = poster }
        }.distinctBy { it.name }
        val total = res.headers["x-wp-totalpages"]?.toIntOrNull()
        return items to (list.size() > 0 && (total == null || page < total))
    }

    override suspend fun load(url: String): LoadResponse? {
        CsMore.load(this, url)?.let { return it }
        val doc = app.get(url, headers = headers).document
        val heading = doc.selectFirst(".info-single h1")?.text()?.trim() ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim() ?: return null
        val seriesLink = doc.select("ol.breadcrumb a[href*=/series/]").firstOrNull()
        val poster = doc.selectFirst("img.poster-img")?.attr("src")?.takeIf { it.isNotBlank() } ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst(".info-single .content h5 + p")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val tags = doc.select(".info-single .cat a").map { it.text().trim() }.filter { it.isNotEmpty() }
        val year = doc.selectFirst(".info-single h4 a[href*=/release-year/]")?.text()?.trim()?.toIntOrNull()
        val trailer = doc.selectFirst("[data-trailer-url]")?.attr("data-trailer-url")?.takeIf { it.startsWith("http") }
        if (seriesLink == null && !EPISODE.containsMatchIn(heading)) {
            return newMovieLoadResponse(heading, url, TvType.Movie, url) {
                posterUrl = poster; this.plot = plot; this.tags = tags; this.year = year
                trailer?.let { addTrailer(it) }
            }
        }
        val seriesUrl = seriesLink?.attr("href")
        val title = seriesLink?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: showTitle(heading)
        val episodes = (seriesUrl?.let { seriesEpisodes(it) }.orEmpty().takeIf { it.isNotEmpty() } ?: listOf(url to (episodeNumber(heading) ?: 1)))
            .map { (link, number) -> newEpisode(link) { episode = number; name = "الحلقة $number" } }
        return newTvSeriesLoadResponse(title, seriesUrl ?: url, TvType.AsianDrama, episodes) {
            posterUrl = poster; this.plot = plot; this.tags = tags; this.year = year
            trailer?.let { addTrailer(it) }
        }
    }

    /** The episode posts listed on a series page (and its next pages), by episode number. */
    private suspend fun seriesEpisodes(seriesUrl: String): List<Pair<String, Int>> {
        val found = LinkedHashMap<Int, String>()
        var page = 1
        var next: String? = seriesUrl
        while (next != null && page <= MAX_SERIES_PAGES) {
            val doc = runCatching { app.get(next, headers = headers).document }.getOrNull() ?: break
            collectEpisodes(doc, found)
            page++
            val want = "/page/$page/"
            next = doc.select("a[href*=$want]").firstOrNull()?.attr("href")?.takeIf { it.startsWith(mainUrl) }
        }
        return found.entries.sortedBy { it.key }.map { it.value to it.key }
    }

    private fun collectEpisodes(doc: Document, into: MutableMap<Int, String>) {
        doc.select("a[href^=$mainUrl/]").forEach { a ->
            val href = a.attr("href").substringBefore('#')
            val path = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
            if (path.contains("/series/") || path.contains("/category/") || path.contains("/page/")) return@forEach
            val number = Regex("""-الحلقة-(\d+)""").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            if (!into.containsKey(number)) into[number] = href
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val doc = app.get(data, headers = headers).document
        var found = false
        doc.select("ul.links-server li.server[data-url]").forEach { li ->
            val raw = org.jsoup.parser.Parser.unescapeEntities(li.attr("data-url").trim(), true)
            val link = if (raw.startsWith("//")) "https:$raw" else raw
            if (!link.startsWith("http")) return@forEach
            val host = runCatching { java.net.URI(link).host.orEmpty() }.getOrDefault("")
            when {
                host.contains("mega.nz") -> Unit
                host.contains("cdrama.fun") && link.contains("/videoembed/") -> if (ownServer(link, callback)) found = true
                else -> {
                    val target = if (host.contains("ok.ru")) link.substringBefore('?') else link
                    if (runCatching { loadExtractor(target, "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)) found = true
                }
            }
        }
        return found
    }

    /** CDrama's own server: the free qualities its player offers (720p, 480p and the mobile one), never VIP 1080p. */
    private suspend fun ownServer(embed: String, callback: (ExtractorLink) -> Unit): Boolean {
        val id = embed.substringAfter("/videoembed/").substringBefore('?').substringBefore('/')
        if (id.isBlank()) return false
        val query = embed.substringAfter('?', "")
        val api = "https://cdrama.fun/api/video/$id" + (if (query.isNotEmpty()) "?$query" else "")
        val answer = runCatching { json.readTree(app.get(api, headers = headers + mapOf("Referer" to embed)).text) }.getOrNull() ?: return false
        var any = false
        listOf("hd_url" to 720, "sd_url" to 480, "mq_url" to 360).forEach { (key, quality) ->
            val file = text(answer, key) ?: return@forEach
            val url = if (file.startsWith("http")) file else "https://cdrama.fun/uploads/" + URLEncoder.encode(file, "UTF-8").replace("+", "%20")
            callback(newExtractorLink(name, "CDrama ${if (key == "mq_url") "MQ" else "${quality}p"}", url, ExtractorLinkType.VIDEO) {
                referer = "https://cdrama.fun/"
                this.quality = quality
            })
            any = true
        }
        return any
    }

    private fun text(node: JsonNode, key: String): String? =
        node.path(key).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private fun clean(html: String): String = org.jsoup.parser.Parser.unescapeEntities(html.replace(Regex("<[^>]+>"), ""), false).trim()

    /** A post title without its episode part ("… الحلقة 12 الأخيرة" → "…"). */
    private fun showTitle(title: String): String = title.replace(Regex("""\s*(الحلقة|حلقة)\s*\d+.*$"""), "").trim().ifBlank { title }

    private fun episodeNumber(title: String): Int? = EPISODE.find(title)?.groupValues?.get(2)?.toIntOrNull()

    private companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
        const val PER_PAGE = 100
        const val MAX_SERIES_PAGES = 10
        val EPISODE = Regex("""(الحلقة|حلقة)\s*(\d+)""")
    }
}
