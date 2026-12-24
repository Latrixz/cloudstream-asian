package com.ikanbot

import com.csasian.shared.CsAdStrip
import com.csasian.shared.CsMore
import com.csasian.shared.CsSearch
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 爱看机器人 ikanbot (www.ikanbot.com): a finder that gathers films and shows from the Chinese supply networks.
 * Lists: the "hot" tag pages (/hot/index-<movie|tv>-<tag>.html, then -p-N.html) and the categories
 * (/category/<1 电影|2 剧集|18 动漫|19 综艺|20 纪录片>?p=N). Search: /search?q=…; its next pages need the token in
 * the page's own "下一页" link, so that link is remembered per query.
 *
 * A title's page (/play/<id>) names it, its poster (often a Douban picture, which needs a Referer) and `#mtype`
 * (1 = film). The site's own `/api/getResN?videoId=<id>&mtype=<m>` lists its lines, each a supply network's
 * entries as "第01集$https://….m3u8#第02集$…" (open HLS; some networks AES-128 their segments the standard HLS
 * way, with the key in the playlist). The site names them 线路1, 线路2 … in that order, and so does this source.
 * Networks splice ad clips into their playlists; shared/CsAdStrip.kt takes them out while playing.
 */
class IkanbotProvider : MainAPI() {
    override var mainUrl = "https://www.ikanbot.com"
    override var name = "爱看机器人 ikanbot"
    override var lang = "zh"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama, TvType.Documentary)

    private val json = ObjectMapper()
    // No Referer to the site: with one, its Cloudflare rule answers the title pages with a check page; a direct visit
    // (no Referer, as when an address is typed in) is served normally. Douban posters do need it (imageHeaders).
    private val headers get() = mapOf("User-Agent" to UA)
    private val imageHeaders get() = mapOf("Referer" to "$mainUrl/")

    /** The site's tag pages and categories, by the names it shows. */
    override val mainPage = mainPageOf(
        "hot/index-movie-热门" to "热门电影",
        "hot/index-tv-热门" to "热门剧集",
        "hot/index-tv-国产剧" to "国产剧",
        "hot/index-tv-韩剧" to "韩剧",
        "hot/index-tv-日剧" to "日剧",
        "hot/index-tv-美剧" to "美剧",
        "hot/index-tv-港剧" to "港剧",
        "hot/index-tv-日本动画" to "日本动画",
        "hot/index-movie-最新" to "最新电影",
        "hot/index-movie-豆瓣高分" to "豆瓣高分",
        "category/1" to "电影",
        "category/2" to "剧集",
        "category/18" to "动漫",
        "category/19" to "综艺",
        "category/20" to "纪录片",
    )

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = CsAdStrip.interceptor

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data
        val url = when {
            path.startsWith("hot/") -> if (page <= 1) "$mainUrl/$path.html" else "$mainUrl/$path-p-$page.html"
            else -> if (page <= 1) "$mainUrl/$path" else "$mainUrl/$path?p=$page"
        }
        val type = when {
            path.startsWith("hot/index-movie") || path == "category/1" -> TvType.Movie
            path == "category/18" || path.endsWith("日本动画") -> TvType.Anime
            path == "category/20" -> TvType.Documentary
            else -> TvType.TvSeries
        }
        val doc = runCatching { app.get(url, headers = headers).document }.getOrNull()
        val items = doc?.let { cards(it, type) }.orEmpty()
        // The category pages' own paging is broken on the site (?p=3 answers page 1, "下一页" jumps to ?p=18), so
        // they show their newest page only; the tag pages page properly.
        val more = doc != null && items.isNotEmpty() && path.startsWith("hot/") && nextLink(doc) != null
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, more))
    }

    private fun nextLink(doc: Document): String? =
        doc.select("a[href]").firstOrNull { it.text().trim() == "下一页" }?.attr("href")?.trim()?.takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("http")) it else mainUrl + "/" + it.removePrefix("/") }

    /** The poster cards on a list or search page (every link to /play/<id> that holds a picture). */
    private fun cards(doc: Document, type: TvType): List<SearchResponse> =
        doc.select("a[href^=/play/], a[href^=$mainUrl/play/]").mapNotNull { a ->
            val img = a.selectFirst("img") ?: return@mapNotNull null
            val id = PLAY_ID.find(a.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            val title = img.attr("alt").trim().ifBlank { a.text().trim() }.ifBlank { return@mapNotNull null }
            card(id, title, imageOf(img), type)
        }.distinctBy { it.url }

    private fun card(id: String, title: String, poster: String?, type: TvType): SearchResponse =
        if (type == TvType.Movie) newMovieSearchResponse(title, "$mainUrl/play/$id", TvType.Movie) {
            posterUrl = poster; posterHeaders = imageHeaders
        } else newTvSeriesSearchResponse(title, "$mainUrl/play/$id", type) {
            posterUrl = poster; posterHeaders = imageHeaders
        }

    private fun imageOf(img: Element?): String? {
        img ?: return null
        val src = img.attr("data-src").ifBlank { img.attr("src") }.trim()
        if (src.isBlank() || src.startsWith("data:")) return null
        return csPoster(if (src.startsWith("//")) "https:$src" else src)
    }

    // ----- search -----

    /** The "下一页" address the site gave for page N+1 of a query (it carries a token). */
    private val searchNext = ConcurrentHashMap<String, String>()

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val (items, more) = CsSearch.withExtra(query, page, lang) { q, p -> searchOwn(q, p) }
        return newSearchResponseList(items, more)
    }

    private suspend fun searchOwn(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList<SearchResponse>() to false
        val url = if (page <= 1) "$mainUrl/search?q=${URLEncoder.encode(q, "UTF-8")}"
            else searchNext["$q|$page"] ?: return emptyList<SearchResponse>() to false
        val doc = runCatching { app.get(url, headers = headers).document }.getOrNull() ?: return emptyList<SearchResponse>() to false
        val items = doc.select(".media").mapNotNull { box ->
            val a = box.selectFirst("a[href*=/play/]") ?: return@mapNotNull null
            val id = PLAY_ID.find(a.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            val img = box.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.ifBlank { null }
                ?: box.selectFirst(".title-text")?.text()?.trim()?.ifBlank { null } ?: return@mapNotNull null
            card(id, title, imageOf(img), TvType.TvSeries)
        }.distinctBy { it.url }.ifEmpty { cards(doc, TvType.TvSeries) }
        val next = nextLink(doc)
        if (next != null) searchNext["$q|${page + 1}"] = next
        return items to (items.isNotEmpty() && next != null)
    }

    // ----- title -----

    override suspend fun load(url: String): LoadResponse? {
        CsMore.load(this, url)?.let { return it }
        val id = PLAY_ID.find(url)?.groupValues?.get(1) ?: return null
        val doc = app.get("$mainUrl/play/$id", headers = headers).document
        val title = doc.selectFirst("#video_title")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst(".result-info .title")?.text()?.trim() ?: return null
        val mtype = doc.selectFirst("#mtype")?.attr("value")?.trim()?.ifBlank { null } ?: "1"
        val info = doc.select(".result-info h3.meta").map { it.text().trim() }
        val poster = imageOf(doc.selectFirst(".result-info img"))
        val year = info.firstNotNullOfOrNull { YEAR.matchEntire(it)?.value?.toIntOrNull() }
        val yearAt = info.indexOfFirst { YEAR.matches(it) }
        // [aliases, year, region, director/cast]: show what the site shows, without guessing more.
        val plot = buildList {
            info.getOrNull(0)?.takeIf { yearAt != 0 && it.isNotEmpty() }?.let { add("又名：$it") }
            if (yearAt >= 0) info.getOrNull(yearAt + 1)?.takeIf { it.isNotEmpty() }?.let { add("地区：$it") }
            if (yearAt >= 0) info.getOrNull(yearAt + 2)?.takeIf { it.isNotEmpty() }?.let { add("导演/主演：$it") }
        }.joinToString("\n").ifBlank { null }
        val lines = lines(id, mtype)

        if (mtype == "1") {
            return newMovieLoadResponse(title, "$mainUrl/play/$id", TvType.Movie, "$mainUrl/play/$id?mtype=$mtype") {
                posterUrl = poster; posterHeaders = imageHeaders; this.year = year; this.plot = plot
            }
        }
        // Episodes: every name any line has, in the order of the line with the most of them.
        val keys = LinkedHashMap<String, String>()
        lines.sortedByDescending { it.size }.forEach { line -> line.forEach { (name, _) -> keys.putIfAbsentCompat(keyOf(name), name) } }
        val ordered = if (keys.keys.all { it.startsWith("#") }) keys.entries.sortedBy { it.key.removePrefix("#").toInt() } else keys.entries.toList()
        val episodes = ordered.map { (key, name) ->
            newEpisode("$mainUrl/play/$id?mtype=$mtype&ep=${URLEncoder.encode(key, "UTF-8")}") {
                this.name = name
                if (key.startsWith("#")) episode = key.removePrefix("#").toInt()
            }
        }
        val type = when {
            doc.select("a[href*=/category/18]").any { it.hasClass("active") } -> TvType.Anime
            else -> TvType.TvSeries
        }
        return newTvSeriesLoadResponse(title, "$mainUrl/play/$id", type, episodes) {
            posterUrl = poster; posterHeaders = imageHeaders; this.year = year; this.plot = plot
        }
    }

    private fun <K, V> LinkedHashMap<K, V>.putIfAbsentCompat(key: K, value: V) { if (!containsKey(key)) put(key, value) }

    /** "第01集" / "第1集" / "01" → "#1"; anything else (正片, 2026-12-20期 …) stays as it is. */
    private fun keyOf(name: String): String {
        val n = name.trim()
        EPISODE.matchEntire(n)?.let { return "#" + it.groupValues[1].toInt() }
        return n
    }

    /** The title's lines from the site's own API: each a list of (name, m3u8). */
    private suspend fun lines(id: String, mtype: String): List<List<Pair<String, String>>> {
        val answer = runCatching {
            json.readTree(app.get("$mainUrl/api/getResN?videoId=$id&mtype=$mtype", headers = headers + mapOf("X-Requested-With" to "XMLHttpRequest")).text)
        }.getOrNull() ?: return emptyList()
        if (answer.path("state").asInt() != 1) return emptyList()
        return answer.path("data").path("list").mapNotNull { item ->
            val res = runCatching { json.readTree(item.path("resData").asText("")) }.getOrNull() ?: return@mapNotNull null
            val entries = mutableListOf<Pair<String, String>>()
            res.forEach { r: JsonNode ->
                r.path("url").asText("").split('#').forEach { part ->
                    val name = part.substringBefore('$').trim()
                    val link = part.substringAfter('$', "").trim()
                    if (name.isNotEmpty() && link.startsWith("http") && link.endsWith("m3u8", ignoreCase = true)) entries += name to link
                }
            }
            entries.takeIf { it.isNotEmpty() }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val id = PLAY_ID.find(data)?.groupValues?.get(1) ?: return false
        val mtype = Regex("""[?&]mtype=(\d+)""").find(data)?.groupValues?.get(1) ?: "1"
        val key = Regex("""[?&]ep=([^&]+)""").find(data)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        var found = false
        lines(id, mtype).forEachIndexed { i, line ->
            val picked = if (key == null) line else line.filter { keyOf(it.first) == key }
            picked.forEach { (name, link) ->
                val label = if (key == null && line.size > 1) "线路${i + 1} $name" else "线路${i + 1}"
                callback(newExtractorLink(this.name, label, link, ExtractorLinkType.M3U8) {
                    quality = qualityOf(name)
                })
                found = true
            }
        }
        return found
    }

    private fun qualityOf(name: String): Int = when {
        name.contains("4K", true) || name.contains("2160") -> Qualities.P2160.value
        name.contains("1080") -> Qualities.P1080.value
        name.contains("720") -> Qualities.P720.value
        else -> Qualities.Unknown.value
    }

    private companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
        val PLAY_ID = Regex("""/play/(\d+)""")
        val YEAR = Regex("""(19|20)\d\d""")
        val EPISODE = Regex("""(?:第\s*)?0*(\d+)\s*(?:集|话|話)?\s*(?:完结|完結|大结局|大結局|end|END|完)?""")
    }
}
