package com.nbyy

import com.csasian.shared.csPoster
import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
import com.csasian.shared.CsQuality
import com.csasian.shared.CsSearch

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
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
import java.net.URLEncoder

/**
 * 泥巴影院 (nbyy.cc) is a custom server-rendered site (not MacCMS):
 *  - lists:   /filter.html?channel={movie|tv|show|anime}[&region=cn|hk|tw|jp|kr|west][&page=n]  (48 per page)
 *  - search:  /search.html?keyword={q}[&page=n]
 *  - detail:  /detail/{id}.html — episodes are `#play_list_0 li[slug]` (series: ep1..epN, newest first;
 *             movies: versions such as hd / zhong_zi)
 *  - streams: GET /d0vod/{id}-{slug} (or /d0vod/{id} for every version of a movie) ->
 *             {"aps":[{"pd":"<m3u8>","ss":"<server>"}, ...]}
 * Servers differ a lot in quality: some splice ads into the playlist and some hosts are dead, so every
 * m3u8 is probed in parallel, dead ones are dropped and the rest are sorted clean-first.
 */
class NbyyProvider : MainAPI() {
    override var mainUrl = "https://www.nbyy.cc"
    override var name = "泥巴影院 Nbyy"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama,
    )

    private val userAgent =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private val pageHeaders get() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
    private val jsonMapper = ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private data class Row(val label: String, val query: String, val type: TvType)

    private val rows = listOf(
        Row("最新电影", "channel=movie", TvType.Movie),
        Row("最新电视剧", "channel=tv", TvType.TvSeries),
        Row("国产剧", "channel=tv&region=cn", TvType.TvSeries),
        Row("港剧", "channel=tv&region=hk", TvType.TvSeries),
        Row("台剧", "channel=tv&region=tw", TvType.TvSeries),
        Row("韩剧", "channel=tv&region=kr", TvType.AsianDrama),
        Row("日剧", "channel=tv&region=jp", TvType.AsianDrama),
        Row("欧美剧", "channel=tv&region=west", TvType.TvSeries),
        Row("综艺", "channel=show", TvType.TvSeries),
        Row("动漫", "channel=anime", TvType.Anime),
    )

    /**
     * Category browsing (shared/CsBrowse.kt) with the site's own filter page:
     * /filter.html?channel={c}&region={r}&showtype={genre}&year={y}&page={n}, options as listed there
     * (地区 / 类型 / 年份). The page has no sort (newest first) and no keyword, so a search inside a
     * category is the site's normal search.
     */
    private val browse = CsBrowse(this, name, BROWSE_SECTIONS) { id, filters, query, page ->
        if (query.isNotBlank()) return@CsBrowse searchOwn(query, page)
        val params = listOfNotNull(
            "channel=$id",
            filters["region"]?.let { "region=${enc(it)}" },
            filters["showtype"]?.let { "showtype=${enc(it)}" },
            filters["year"]?.let { "year=${enc(it)}" },
            "page=$page",
        ).joinToString("&")
        val type = when (id) {
            "movie" -> TvType.Movie
            "anime" -> TvType.Anime
            else -> TvType.TvSeries
        }
        val items = cards(getPage("$mainUrl/filter.html?$params")) { type }
        items to (items.size >= PAGE_SIZE)
    }

    // On CloudStream the "分类 Categories" row comes first.
    override val mainPage = browse.mainPage(rows.map { MainPageData(it.label, it.query) })

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: com.csasian.shared.CsMore.wrap(this, request, page, mainPageOwn(page, request))

    // Categories SkyStream Dev shows itself (shared/CsCategories.kt); the engine finds these by name.
    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    private fun enc(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    private suspend fun mainPageOwn(page: Int, request: MainPageRequest): HomePageResponse {
        val type = rows.firstOrNull { it.query == request.data }?.type ?: TvType.TvSeries
        val document = getPage("$mainUrl/filter.html?${request.data}&page=$page")
        val items = cards(document) { type }
        return newHomePageResponse(request.name, items, items.size >= PAGE_SIZE)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    // Page 1 also searches the title in Chinese when it was typed in another language (shared/CsSearch.kt).
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> =
        CsSearch.withExtra(query, page, lang) { q, p -> searchOwn(q, p) }

    private suspend fun searchOwn(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        if (query.isBlank()) return emptyList<SearchResponse>() to false
        val encoded = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val document = getPage("$mainUrl/search.html?keyword=$encoded&page=$page")
        val results = cards(document) { remark -> guessType(remark) }
        return results to (results.size >= PAGE_SIZE)
    }

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    // A "分类 Categories" card opens the category page (browse.load first: it checks who is asking).
    override suspend fun load(url: String): LoadResponse =
        browse.load(url) ?: com.csasian.shared.CsMore.load(this, url) ?: loadPage(url).also { CsBackup.remember(this, it) }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data) // ▶ on a category's own page opens the category page again.
        return CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
            loadOwnLinks(data, isCasting, subtitleCallback, callback)
        }
    }

    private suspend fun loadPage(url: String): LoadResponse {
        val detailUrl = url.substringBefore('#')
        val id = idOf(detailUrl) ?: throw ErrorLoadingException("无效的影片地址")
        val document = getPage(detailUrl)
        val title = (document.selectFirst("h1.player-title")?.text()?.trim()
            ?: document.title().substringBefore(" - ").trim()).ifBlank { throw ErrorLoadingException("找不到影片标题") }
        val poster = document.selectFirst("img#cover")?.attr("src")?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            ?: "$mainUrl/imgs1/$id.jpg"
        val info = { label: String ->
            document.select(".intro-detail-item").firstOrNull { it.selectFirst(".item-title")?.text()?.contains(label) == true }
                ?.selectFirst(".item-content")?.text()?.trim()?.ifBlank { null }
        }
        val people = { label: String, limit: Int ->
            info(label)?.split(',', '，', '/', '、')?.map { it.trim() }
                ?.filter { it.isNotBlank() && it != "内详" }?.distinct()?.take(limit).orEmpty()
        }
        val tagTexts = document.select(".qy-player-tag span.tag-item").map { it.text().trim() }.filter { it.isNotBlank() }
        val year = tagTexts.firstOrNull { Regex("""^\d{4}$""").matches(it) }?.toIntOrNull()
        val tags = tagTexts.filter { !Regex("""^\d{4}$""").matches(it) }
            .flatMap { it.split('/') }.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val actors = (people("主演", 20).map { ActorData(Actor(it)) } +
            people("导演", 3).map { ActorData(Actor(it), roleString = "导演") }).ifEmpty { null }
        val plot = info("简介")

        val entries = parseEpisodes(document)
        if (entries.isEmpty()) throw ErrorLoadingException("此影片暂无播放来源")
        val isSeries = entries.any { it.number != null }
        val type = when {
            !isSeries -> TvType.Movie
            tags.any { it.contains("动画") || it.contains("动漫") } -> TvType.Anime
            else -> TvType.TvSeries
        }
        val recommended = cards(document) { remark -> guessType(remark) }
            .filter { it.url != detailUrl }.take(MAX_RECOMMENDATIONS)

        return if (!isSeries) {
            // /d0vod/{id} returns the servers of every version (HD, 中字, ...) at once.
            newMovieLoadResponse(title, detailUrl, type, detailUrl) {
                posterUrl = csPoster(poster)
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = actors
                this.recommendations = recommended
            }
        } else {
            // The site lists the newest episode first; numbered episodes go in order, extras after.
            val ordered = entries.filter { it.number != null }.sortedBy { it.number } +
                entries.filter { it.number == null }
            val episodes = ordered.mapIndexed { position, entry ->
                newEpisode("$detailUrl#${entry.slug}") {
                    name = entry.name.ifBlank { "第 ${entry.number ?: (position + 1)} 集" }
                    episode = entry.number ?: (position + 1)
                }
            }
            newTvSeriesLoadResponse(title, detailUrl, type, episodes) {
                posterUrl = csPoster(poster)
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = actors
                this.recommendations = recommended
            }
        }
    }

    private suspend fun loadOwnLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // data = https://www.nbyy.cc/detail/{id}.html[#{slug}]  (no slug for movies)
        val detailUrl = data.substringBefore('#')
        val id = idOf(detailUrl) ?: return false
        val slug = data.substringAfter('#', "").trim()
        var servers = servers(id, slug)
        if (servers.isEmpty() && slug.isBlank()) {
            // Fallback for movies: ask for the first listed version explicitly.
            parseEpisodes(getPage(detailUrl)).firstOrNull()?.let { servers = servers(id, it.slug) }
        }
        val candidates = servers.filter { !it.pd.isNullOrBlank() && it.pd.startsWith("http") }
            .distinctBy { it.pd }
            .sortedBy { rank(it.server) } // stable: keeps the site's order within a rank
        if (candidates.isEmpty()) return false

        // Probe every m3u8 at once and drop the dead/blocked ones.
        val alive = coroutineScope {
            candidates.map { server -> async { probe(server.pd!!)?.let { server to it } } }.awaitAll().filterNotNull()
        }

        val seen = mutableMapOf<String, Int>()
        alive.forEach { (server, height) ->
            val count = (seen[server.server] ?: 0) + 1
            seen[server.server] = count
            val label = buildString {
                append("泥巴 ").append(server.server)
                if (count > 1) append(' ').append(count)
                if (server.server in ADS_SERVERS) append(" (有广告 ads)")
            }
            callback(
                newExtractorLink(name, label, server.pd!!, ExtractorLinkType.M3U8) {
                    referer = "$mainUrl/"
                    // Servers with spliced-in ads are only tried after the clean ones.
                    quality = if (server.server in ADS_SERVERS) Qualities.P144.value else height
                },
            )
        }
        return alive.isNotEmpty()
    }

    private suspend fun servers(id: String, slug: String): List<Ap> = runCatching {
        val url = if (slug.isBlank()) "$mainUrl/d0vod/$id" else "$mainUrl/d0vod/$id-$slug"
        jsonMapper.readValue(app.get(url, headers = pageHeaders).text, D0vodResponse::class.java).aps.orEmpty()
    }.getOrDefault(emptyList())

    /**
     * Fetches the playlist with a short timeout. Returns null when the host is dead or the reply isn't a
     * playlist (some hosts answer 200 with an empty body or a "region denied" page); otherwise the best
     * RESOLUTION height in a master playlist, or Qualities.Unknown.
     */
    private suspend fun probe(url: String): Int? = withTimeoutOrNull(PROBE_TIMEOUT_MS + 500) {
        runCatching {
            val response = app.get(url, headers = mapOf("User-Agent" to userAgent), timeout = PROBE_TIMEOUT_MS / 1000)
            val text = response.text
            if (!response.isSuccessful || !text.contains("#EXTM3U")) return@runCatching null
            Regex("""RESOLUTION=\d+x(\d+)""").findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
                ?: Qualities.Unknown.value
        }.getOrNull()
    }

    private fun rank(server: String): Int = when (server) {
        in CLEAN_SERVERS -> CLEAN_SERVERS.indexOf(server)
        in ADS_SERVERS -> 100
        else -> 50
    }

    private suspend fun getPage(url: String): Document = app.get(url, headers = pageHeaders).document

    private fun idOf(url: String): String? = Regex("""/detail/(\d+)""").find(url)?.groupValues?.get(1)

    private data class EpisodeEntry(val slug: String, val name: String) {
        val number: Int? get() = Regex("""^ep(\d+)$""").find(slug)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun parseEpisodes(document: Document): List<EpisodeEntry> =
        document.select("#play_list_0 li[slug]").mapNotNull { li ->
            val slug = li.attr("slug").trim().ifBlank { return@mapNotNull null }
            EpisodeEntry(slug, li.text().trim())
        }.distinctBy { it.slug }

    private fun guessType(remark: String): TvType =
        if (Regex("""集|期|更新""").containsMatchIn(remark)) TvType.TvSeries else TvType.Movie

    /** Every poster card (li.qy-mod-li) on a list/search/detail page. */
    private fun cards(document: Document, typeOf: (String) -> TvType): List<SearchResponse> =
        document.select("li.qy-mod-li").mapNotNull { it.toCard(typeOf) }.distinctBy { it.url }

    private fun Element.toCard(typeOf: (String) -> TvType): SearchResponse? {
        val link = selectFirst("a[href*=/detail/]") ?: return null
        val href = fixUrl(link.attr("href"))
        val id = idOf(href) ?: return null
        val title = (selectFirst(".title-wrap a[title]")?.attr("title")?.trim()?.ifBlank { null }
            ?: selectFirst("img[alt]")?.attr("alt")?.trim()
            ?: selectFirst(".title-wrap .main")?.text()?.trim()).orEmpty().ifBlank { return null }
        val remark = selectFirst(".icon-br .qy-mod-label")?.text()?.trim().orEmpty()
        val score = (selectFirst(".label-score")?.text() ?: selectFirst(".icon-tr .qy-mod-label")?.text())
            ?.trim()?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 }
        val poster = "$mainUrl/imgs1/$id.jpg"
        val type = typeOf(remark)
        return if (type == TvType.Movie) {
            newMovieSearchResponse(title, href, type) {
                posterUrl = csPoster(poster)
                this.score = score?.let { Score.from10(it) }
                quality = CsQuality.from(remark)
            }
        } else {
            newTvSeriesSearchResponse(title, href, type) {
                posterUrl = csPoster(poster)
                this.score = score?.let { Score.from10(it) }
                quality = CsQuality.from(remark)
            }
        }
    }

    data class D0vodResponse(@JsonProperty("aps") val aps: List<Ap>? = null)

    data class Ap(
        @JsonProperty("pd") val pd: String? = null,
        @JsonProperty("ss") val ss: String? = null,
    ) {
        @get:JsonIgnore
        val server: String get() = ss?.trim()?.ifBlank { null } ?: "线路"
    }

    companion object {
        private const val PAGE_SIZE = 48

        private fun opts(vararg pairs: Pair<String, String>) = pairs.map { (v, label) -> CsCategories.Option(v, label) }

        /** 地区 from /filter.html (the same for every channel). */
        private val REGIONS = opts(
            "cn" to "大陆", "hk" to "香港", "tw" to "台湾", "jp" to "日本", "kr" to "韩国", "west" to "欧美",
            "th" to "泰国", "sg-my-th" to "新马泰", "other" to "其它",
        )

        private val RECENT_YEARS = (2026 downTo 2015).map { it.toString() to it.toString() }.toTypedArray()

        /** The channels and their 类型 / 年份 lists as /filter.html shows them. */
        private val BROWSE_SECTIONS = listOf(
            "movie" to "电影" to opts(
                "mao-xian" to "冒险", "ju-qing" to "剧情", "dong-zuo" to "动作", "dong-hua" to "动画电影", "tong-xing" to "同性",
                "xi-ju" to "喜剧", "qi-huan" to "奇幻", "kong-bu" to "恐怖", "xuan-yi" to "悬疑", "jing-xiong" to "惊悚",
                "zhan-zheng" to "战争", "ge-wu" to "歌舞", "zhai-nan" to "灾难", "ai-qing" to "爱情", "fan-zui" to "犯罪",
                "ke-huan" to "科幻", "jing-dian" to "经典", "wang-luo" to "网络电影",
            ),
            "tv" to "电视剧" to opts(
                "ou-xiang" to "偶像", "jun-lv" to "军旅", "ju-qing" to "剧情", "dong-zuo" to "动作", "li-shi" to "历史",
                "mao-xian" to "历险", "gu-zhuang" to "古装", "tong-xing" to "同性", "shang-zhan" to "商战", "xi-ju" to "喜剧",
                "qi-huan" to "奇幻", "gong-ting" to "宫廷", "jia-ting" to "家庭", "xuan-yi" to "悬疑", "jing-song" to "惊悚",
                "zhan-zheng" to "战争", "wu-xia" to "武侠", "jiang-hu" to "江湖", "ai-qing" to "爱情", "xuan-huan" to "玄幻",
                "shen-hua" to "神话", "ke-huan" to "科幻", "chuan-yue" to "穿越", "zui-an" to "罪案", "yan-qing" to "言情",
                "jing-fei" to "警匪", "die-zhan" to "谍战", "du-shi" to "都市", "qing-chun" to "青春",
            ),
            "show" to "综艺" to opts(
                "qing-gan" to "情感", "gao-xiao" to "搞笑", "wan-hui" to "晚会", "yan-chang-hui" to "演唱会", "yin-yue" to "音乐",
                "zhen-ren-xiu" to "真人秀", "mei-shi" to "美食", "jing-ji" to "竞技", "wang-zong" to "网综", "tuo-kou-xiu" to "脱口秀",
                "fang-tan" to "访谈", "xuan-xiu" to "选秀", "other" to "其它",
            ),
            "anime" to "动漫" to opts(
                "mao-xian" to "冒险", "movie" to "动画电影", "shao-nv" to "少女", "lian-ai" to "恋爱", "tui-li" to "推理",
                "ji-zhan" to "机战", "xiao-yuan" to "校园", "ge-dou" to "格斗", "zhi-yu" to "治愈", "pao-mian" to "泡面",
                "ling-yi" to "灵异", "re-xue" to "热血", "bao-xiao" to "爆笑", "ke-huan" to "科幻", "chuan-yue" to "穿越",
                "jing-ji" to "竞技", "dan-mei" to "耽美", "mo-huan" to "魔幻", "other" to "其它",
            ),
        ).map { (section, genres) ->
            val (id, label) = section
            // Movies list single years back to 2015; the other channels also offer decades.
            val years = opts(*RECENT_YEARS) + if (id == "movie") opts("lt__2015" to "更早") else opts(
                "2014-2011" to "2014-2011", "2010-2000" to "2010-2000", "1999-1990" to "90年代",
                "1989-1980" to "80年代", "1979-0" to "更早",
            )
            CsBrowse.Section(
                id, label,
                filters = listOf(
                    CsCategories.Filter("showtype", "类型", genres),
                    CsCategories.Filter("region", "地区", REGIONS),
                    CsCategories.Filter("year", "年份", years),
                ),
            )
        }
        private const val MAX_RECOMMENDATIONS = 18
        private const val PROBE_TIMEOUT_MS = 5000L

        /** Ad-free servers, best first. */
        private val CLEAN_SERVERS = listOf("wjzy2", "hnzy", "ukzy")

        /** Servers that splice ad clips into the playlist; listed last and labelled. */
        private val ADS_SERVERS = setOf("ffzy", "lzzy", "mdzy")
    }
}
