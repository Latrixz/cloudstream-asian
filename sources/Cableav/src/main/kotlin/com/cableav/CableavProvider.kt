package com.cableav

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * CableAV (cableav.video), an 18+ site made on the server:
 *  - a section: /t/{section}[/{subsection}]?or=viewed|likes&page=N, 36 cards a page
 *    (<article …><a data-post-id href="/v/{id}"><img data-src="/uploads/…" alt="{title}">…
 *    <a data-cat-id href="/t/{section}">{section}</a>); search: /search?q=&page=N, the same cards
 *  - a video: /v/{id}; its info list has <dt>分类</dt><dd><a href="/t/{section}">, og:description often says
 *    "…分类：{section}，时长 h:mm:ss，标签：a、b、c。", <p class="wi-desc"> a description, and the player
 *    iframe is /player?video={/play/tai/{hash}.m3u8}: plain HLS (AES-128 with the key on the site).
 * Only the studio, Japanese AV, OnlyFans and 网红直播 sections are offered: [EXCLUDED] sections
 * (探花, 自拍流出) are left out of search results and won't open.
 *
 * Kept apart from the shared helpers (CsBrowse, CsSearch…), which drop anything adult by design.
 */
class CableavProvider : MainAPI() {
    override var mainUrl = "https://cableav.video"
    override var name = "CableAV"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val headers get() = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")

    // The site's menu words. Each row is a section (or AV大全's subsection), newest first.
    override val mainPage = mainPageOf(
        "国内片商" to "国内片商",
        "AV大全" to "AV大全",
        "AV大全/中文字幕" to "中文字幕",
        "AV大全/日本有码" to "日本有码",
        "AV大全/日本无码" to "日本无码",
        "AV大全/无码破解" to "无码破解",
        "网红直播" to "网红直播",
        "OnlyFans" to "OnlyFans",
        "国内片商?or=viewed" to "国内片商 · 最多播放",
        "AV大全?or=viewed" to "AV大全 · 最多播放",
    )

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.substringBefore('?')
        val sort = request.data.substringAfter('?', "")
        val query = listOfNotNull(sort.ifEmpty { null }, if (page > 1) "page=$page" else null).joinToString("&")
        val url = "$mainUrl/t/" + path.split('/').joinToString("/") { enc(it) } + if (query.isEmpty()) "" else "?$query"
        val html = app.get(url, headers = headers, timeout = 20L).text
        val section = path.substringBefore('/')
        return newHomePageResponse(request.name, cards(html, section), lastPage(html) > page)
    }

    /** The page's cards, without those from [EXCLUDED] sections. [fallback] is the section of a list page. */
    private fun cards(html: String, fallback: String?): List<SearchResponse> =
        html.split("<article ").drop(1).mapNotNull { block ->
            val href = VIDEO.find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            val section = SECTION.find(block)?.groupValues?.get(1)?.let { decode(it) } ?: fallback ?: return@mapNotNull null
            if (section in EXCLUDED) return@mapNotNull null
            val title = unescape(ALT.find(block)?.groupValues?.get(1)?.ifBlank { null }
                ?: WATCH_TITLE.find(block)?.groupValues?.get(1) ?: return@mapNotNull null)
            newMovieSearchResponse(title, mainUrl + href, TvType.NSFW) {
                posterUrl = (IMG.find(block)?.groupValues?.get(1))?.let { if (it.startsWith("/")) mainUrl + it else it }
            }
        }.distinctBy { it.url }

    private fun lastPage(html: String): Int = PAGE.findAll(html).maxOfOrNull { it.groupValues[1].toInt() } ?: 1

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, more) = searchPage(query, page)
        return newSearchResponseList(items, more)
    }

    /**
     * One page of results: [PER_PAGE] of the site's pages at once, since leaving out the
     * excluded sections can empty a single page (and an empty page ends the app's paging).
     */
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> = coroutineScope {
        val q = query.trim().ifEmpty { return@coroutineScope emptyList<SearchResponse>() to false }
        val first = (page - 1) * PER_PAGE + 1
        val pages = (first until first + PER_PAGE).map { n ->
            async {
                runCatching { app.get("$mainUrl/search?q=${enc(q)}&page=$n", headers = headers, timeout = 20L).text }.getOrNull()
            }
        }.awaitAll()
        val firstHtml = pages.first() ?: throw ErrorLoadingException("CableAV didn't answer")
        val last = pages.filterNotNull().maxOf { lastPage(it) }
        val items = pages.filterNotNull().flatMap { cards(it, null) }.distinctBy { it.url }
        items to (last >= first + PER_PAGE && firstHtml.contains("/v/"))
    }

    override suspend fun load(url: String): LoadResponse {
        val html = app.get(url, headers = headers, timeout = 20L).text
        val title = meta(html, "og:title") ?: throw ErrorLoadingException("Video not found")
        val description = meta(html, "og:description").orEmpty()
        val section = sectionOf(html) ?: throw ErrorLoadingException("Not offered here")
        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            posterUrl = meta(html, "og:image")
            tags = (listOf(section) + description.substringAfter("标签：", "").substringBefore("。").split("、"))
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            duration = DURATION.find(description)?.let { m ->
                val (h, mi, s) = m.destructured
                h.toInt() * 60 + mi.toInt() + if (s.toInt() >= 30) 1 else 0
            }
            plot = DESC.find(html)?.groupValues?.get(1)?.let { unescape(it.replace(Regex("<[^>]+>"), "")) }?.ifBlank { null }
                ?: description.substringBefore("。CableAV").ifBlank { null }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = app.get(data, headers = headers, timeout = 20L).text
        if (sectionOf(html) == null) return false
        val video = PLAYER.find(html)?.groupValues?.get(1)?.let { decode(unescape(it)) } ?: return false
        val m3u8 = if (video.startsWith("http")) video else mainUrl + video
        callback(
            newExtractorLink(name, name, m3u8, ExtractorLinkType.M3U8) {
                quality = Qualities.Unknown.value
                referer = "$mainUrl/"
                headers = mapOf("User-Agent" to USER_AGENT)
            },
        )
        return true
    }

    /** The video's section from its 分类 field; null when it's missing or [EXCLUDED] (so the video isn't offered). */
    private fun sectionOf(html: String): String? =
        FIELD.find(html)?.groupValues?.get(1)?.let { decode(it) }?.takeIf { it !in EXCLUDED }

    private fun meta(html: String, property: String): String? =
        Regex("""<meta property="${Regex.escape(property)}" content="([^"]*)"""").find(html)?.groupValues?.get(1)
            ?.let { unescape(it) }?.ifBlank { null }

    private fun decode(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&#039;", "'").replace("&#39;", "'").replace("&quot;", "\"")
        .replace("&lt;", "<").replace("&gt;", ">").trim()

    companion object {
        /** Sections left out: their videos are presented as hidden-camera or leaked recordings. */
        private val EXCLUDED = setOf("探花", "自拍流出")
        private const val PER_PAGE = 3
        private val VIDEO = Regex("""href="(/v/\d+)"""")
        private val SECTION = Regex("""data-cat-id="[^"]*" href="/t/([^"/?]+)""")
        private val ALT = Regex("""<img[^>]*\balt="([^"]*)"""")
        private val WATCH_TITLE = Regex("""data-title="([^"]*)"""")
        private val IMG = Regex("""<img[^>]*\bdata-src="([^"]+)"""")
        private val PAGE = Regex("""(?:[?&]|&amp;)page=(\d+)""")
        private val FIELD = Regex("""<dt>分类</dt>\s*<dd>\s*<a href="/t/([^"/?]+)""")
        private val DESC = Regex("""<p class="wi-desc">(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
        private val PLAYER = Regex("""id="v2-player"[^>]*\bsrc="/player\?video=([^"&]+)""")
        private val DURATION = Regex("""时长 (\d+):(\d\d):(\d\d)""")
    }
}
