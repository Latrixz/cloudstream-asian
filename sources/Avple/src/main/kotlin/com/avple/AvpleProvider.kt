package com.avple

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder

/**
 * Avple (avple.tv), an 18+ Next.js site. Every page sits behind a Cloudflare check, so pages go through the
 * app's CloudflareKiller (a hidden WebView; it only gets through when the check passes on its own). The
 * video files are on an open CDN.
 *  - lists: /tags/{id}/{page}/date and /search?key=…; the page's __NEXT_DATA__ holds the videos
 *    ({_id, title, img_preview, timeLengh, tags, acters, code}) and totalPage
 *  - a video: /video/{_id}; pageProps.instance adds img_normal, play (a path such as
 *    hls/{hash}/playlist.m3u8) and play_source_type, which picks the CDN host the site's player uses.
 * Videos tagged with an [EXCLUDED] tag (self-shot / hidden-camera / leaked kinds) are left out everywhere.
 *
 * Kept apart from the shared helpers (CsBrowse, CsSearch…), which drop anything adult by design.
 */
class AvpleProvider : MainAPI() {
    override var mainUrl = "https://avple.tv"
    override var name = "Avple"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val cloudflare = CloudflareKiller()
    private val mapper = ObjectMapper()

    // Until the check is passed once, pages are fetched one at a time so the home rows don't each open
    // a solver WebView.
    private val challengeLock = Mutex()
    @Volatile private var cleared = false

    // The site's menu: its studio tags, in its own words (國產自拍 and FC2PPV left out).
    override val mainPage = mainPageOf(
        "121" to "麻豆傳媒",
        "123" to "果凍傳媒",
        "124" to "皇家華人",
        "125" to "精東影業",
        "126" to "天美傳媒",
        "127" to "星空無限傳媒",
        "128" to "樂播傳媒",
        "129" to "蜜桃傳媒",
        "130" to "烏鴉傳媒",
        "122" to "SWAG",
    )

    private suspend fun page(url: String): JsonNode {
        val fetch = suspend { app.get(url, referer = "$mainUrl/", interceptor = cloudflare, timeout = 30L) }
        val res = if (cleared) fetch() else challengeLock.withLock { fetch() }
        val json = NEXT_DATA.find(res.text)?.groupValues?.get(1)
            ?: throw ErrorLoadingException(
                if (res.code == 403 || res.code == 503) "Avple's Cloudflare check didn't pass. Try again in a moment" else "Avple didn't answer (${res.code})",
            )
        cleared = true
        return mapper.readTree(json).path("props").path("pageProps")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val props = page("$mainUrl/tags/${request.data}/$page/date")
        return newHomePageResponse(request.name, cards(props), page < totalPages(props))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val props = page("$mainUrl/search?key=$q" + if (page > 1) "&page=$page" else "")
        return newSearchResponseList(cards(props), page < totalPages(props))
    }

    /** The page's video list: the longest array of {_id, title} objects anywhere in its props. */
    private fun cards(props: JsonNode): List<SearchResponse> {
        var best: List<JsonNode> = emptyList()
        fun walk(n: JsonNode) {
            if (n.isArray) {
                val videos = n.filter { it.isObject && it.has("_id") && it.has("title") }
                if (videos.size > best.size) best = videos
            }
            if (n.isContainerNode) n.forEach { walk(it) }
        }
        walk(props)
        return best.filterNot { excluded(it) }.mapNotNull { v ->
            val id = v.text("_id") ?: return@mapNotNull null
            newMovieSearchResponse(v.text("title") ?: return@mapNotNull null, "$mainUrl/video/$id", TvType.NSFW) {
                posterUrl = v.text("img_preview") ?: v.text("img_normal")
            }
        }.distinctBy { it.url }
    }

    private fun totalPages(props: JsonNode): Int {
        var total = 1
        fun walk(n: JsonNode) {
            if (n.isObject) n.fields().forEach { (k, v) ->
                if (k == "totalPage" && v.canConvertToInt()) total = maxOf(total, v.asInt())
                else if (k == "totalPage" && v.isTextual) total = maxOf(total, v.asText().toIntOrNull() ?: 1)
                else walk(v)
            }
        }
        walk(props)
        return total
    }

    private fun excluded(v: JsonNode): Boolean =
        v.get("tags")?.any { t -> EXCLUDED.any { t.asText().equals(it, ignoreCase = true) } } == true

    override suspend fun load(url: String): LoadResponse {
        val v = page(url).get("instance")?.takeIf { it.has("_id") } ?: throw ErrorLoadingException("Video not found")
        if (excluded(v)) throw ErrorLoadingException("Not offered here")
        // The play path and its source type travel with the video, so pressing play needs no second page load
        // (each Avple page waits on its Cloudflare check).
        val play = v.text("play")
        val data = if (play != null) "$DATA_TAG${v.get("play_source_type")?.asInt() ?: 0}|$play" else url
        return newMovieLoadResponse(v.text("title") ?: "Avple", url, TvType.NSFW, data) {
            posterUrl = v.text("img_normal") ?: v.text("img_preview")
            tags = listOfNotNull(v.text("code")) + v.get("acters")?.mapNotNull { it.asText().ifBlank { null } }.orEmpty() +
                v.get("tags")?.mapNotNull { it.asText().ifBlank { null } }.orEmpty()
            duration = v.text("timeLengh")?.split(":")?.mapNotNull { it.toIntOrNull() }?.let { p ->
                when (p.size) { 3 -> p[0] * 60 + p[1]; 2 -> p[0]; else -> null }
            }
            year = v.text("release")?.take(4)?.toIntOrNull()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val urls = if (data.startsWith(DATA_TAG)) {
            val rest = data.removePrefix(DATA_TAG)
            streams(rest.substringBefore('|').toIntOrNull() ?: 0, rest.substringAfter('|'))
        } else {
            // A video saved before this version: its page is read for the play path.
            val v = page(data).get("instance") ?: return false
            if (excluded(v)) return false
            streams(v.get("play_source_type")?.asInt() ?: 0, v.text("play") ?: return false)
        }
        urls.forEachIndexed { i, u ->
            callback(
                newExtractorLink(name, if (i == 0) name else "$name (mirror $i)", u, if (u.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    quality = Qualities.Unknown.value
                    referer = "$mainUrl/"
                },
            )
        }
        return urls.isNotEmpty()
    }

    /** Where the site's player gets [play] from, by its source type: a few of its CDN hosts. */
    private fun streams(type: Int, play: String): List<String> {
        if (play.startsWith("http")) return listOf(play)
        val path = play.trimStart('/')
        return when (type) {
            12, 13, 14, 17, 18 -> HOSTS.map { "https://${it}1.cdnedge.live/file/avple-asserts/$path" }
            2, 3, 4, 7, 8 -> HOSTS.map { "https://$it.cdnedge.live/file/avple-images/$path" }
            1, 1001 -> listOf("https://hqua8q61at.cdnedge.live/file/avple-images/$path")
            else -> emptyList()
        }
    }

    private fun JsonNode.text(key: String): String? = get(key)?.takeIf { !it.isNull }?.asText()?.trim()?.ifBlank { null }

    companion object {
        private const val DATA_TAG = "avple-play:"
        /** Tags left out: self-shot, hidden-camera and leaked kinds, and FC2PPV. */
        private val EXCLUDED = setOf("國產自拍", "国产自拍", "探花", "自拍流出", "素人自拍", "偷拍", "FC2PPV", "FC2")
        private val HOSTS = listOf("99fnq", "d862cp", "q2cyl7")
        private val NEXT_DATA = Regex("""<script id="__NEXT_DATA__" type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
    }
}
