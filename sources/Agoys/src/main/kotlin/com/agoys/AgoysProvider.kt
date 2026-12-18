package com.agoys

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.csasian.shared.CsBrowse
import com.fasterxml.jackson.annotation.JsonProperty
import com.csasian.shared.CsCategories
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class AgoysProvider : MainAPI() {
    override var mainUrl = "https://www.agoys.com"
    override var name = "ago影院 Agoys"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Documentary)

    private data class Row(val path: String, val label: String, val type: TvType)
    private val rows = listOf(
        Row("film", "电影", TvType.Movie),
        Row("tvseries", "电视剧", TvType.TvSeries),
        Row("varietyshow", "综艺", TvType.TvSeries),
        Row("anime", "动漫", TvType.Anime),
        Row("shortplay", "短剧", TvType.TvSeries),
        Row("tvseries/0-6-0", "韩剧", TvType.TvSeries),
        Row("tvseries/0-2-0", "欧美剧", TvType.TvSeries),
        Row("documentary", "纪录片", TvType.Documentary),
    )

    private val areas = listOf(
        "1" to "中国大陆", "2" to "美国", "3" to "香港", "4" to "台湾", "5" to "日本",
        "6" to "韩国", "7" to "英国", "8" to "法国", "9" to "德国", "10" to "意大利",
        "11" to "西班牙", "12" to "印度", "13" to "泰国", "14" to "俄罗斯", "15" to "伊朗",
        "16" to "加拿大", "17" to "澳大利亚", "18" to "爱尔兰", "19" to "瑞典", "20" to "巴西", "21" to "丹麦",
    )
    private val fullGenres = listOf(
        "1" to "剧情", "2" to "喜剧", "3" to "动作", "4" to "爱情", "5" to "科幻", "6" to "悬疑",
        "7" to "惊悚", "8" to "恐怖", "9" to "犯罪", "10" to "同性", "11" to "音乐", "12" to "歌舞",
        "13" to "传记", "14" to "历史", "15" to "战争", "16" to "西部", "17" to "奇幻", "18" to "冒险",
        "19" to "灾难", "20" to "武侠", "21" to "伦理",
    )
    private val varietyGenres = listOf("1" to "真人秀", "2" to "脱口秀", "3" to "纪录片", "4" to "传记", "5" to "歌舞")
    private val shortGenres = fullGenres.take(8)
    private fun options(values: List<Pair<String, String>>) = values.map { CsCategories.Option(it.first, it.second) }
    private fun section(row: Row, genres: List<Pair<String, String>>) = CsBrowse.Section(
        id = row.path.substringBefore('/'),
        name = row.label,
        filters = listOf(
            CsCategories.Filter("genre", "类型", options(genres)),
            // The site's 短剧 page only offers 中国大陆; other regions are ignored there.
            CsCategories.Filter("area", "地区", options(if (row.path == "shortplay") areas.take(1) else areas)),
            CsCategories.Filter("year", "年份", (2026 downTo 2005).map { CsCategories.Option(it.toString()) } + CsCategories.Option("1", "其他")),
        ),
    )
    private val browse = CsBrowse(
        this,
        name,
        rows.filterNot { it.path.contains('/') }.map { row ->
            section(row, when (row.path) {
                "varietyshow" -> varietyGenres
                "shortplay" -> shortGenres
                else -> fullGenres
            })
        },
        includeAdultOptions = true,
    ) { id, filters, query, page ->
        if (query.isNotBlank()) {
            searchPage(query, page).let { it.items to it.hasNext }
        } else {
            val genre = filters["genre"].orEmpty().ifBlank { "0" }
            val area = filters["area"].orEmpty().ifBlank { "0" }
            val year = filters["year"].orEmpty().ifBlank { "0" }
            val type = rows.firstOrNull { it.path == id }?.type
            listPage("$mainUrl/filter/$id/$genre-$area-$year", page, type)
        }
    }

    /**
     * Agoys lists: the last path number picks the order (0 新上线, 1 热播榜, 2 好评榜). Each order is
     * capped at 200 titles: page 1 is the HTML page, pages 2–7 come as JSON from `?page=N`, which is
     * what the site's own infinite scroll calls. App pages 1–7 walk the first order, 8–14 the second,
     * 15–21 the third (about 600 different titles for a full section). A list shorter than 200 means a
     * narrow filter whose three orders hold the same titles, so it stops there.
     */
    private suspend fun listPage(base: String, appPage: Int, hint: TvType?): Pair<List<SearchResponse>, Boolean> {
        if (appPage < 1 || appPage > SORTS * PAGES_PER_LIST) return emptyList<SearchResponse>() to false
        val sort = (appPage - 1) / PAGES_PER_LIST
        val sub = (appPage - 1) % PAGES_PER_LIST + 1
        val url = "$base-$sort"
        val items = if (sub == 1) cards(app.get(url).document, hint) else jsonCards("$url?page=$sub", hint)
        val hasNext = if (sub < PAGES_PER_LIST) items.size >= PAGE_SIZE else items.isNotEmpty() && sort < SORTS - 1
        return items to hasNext
    }

    private data class JsonList(@JsonProperty("list") val list: List<JsonItem>? = null)
    private data class JsonItem(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("image") val image: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("note") val note: String? = null,
    )

    private suspend fun jsonCards(url: String, hint: TvType?): List<SearchResponse> =
        runCatching { app.get(url, referer = "$mainUrl/").parsed<JsonList>().list }.getOrNull().orEmpty().mapNotNull { item ->
            val href = item.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.title?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newMovieSearchResponse(title, fixUrl(href), hint ?: guessType(href)) {
                posterUrl = item.image?.takeIf { it.isNotBlank() }?.let(::fixUrl)
                quality = getQualityFromString(item.note.orEmpty())
            }
        }.distinctBy { it.url }

    private suspend fun searchPage(query: String, page: Int): SearchResponseList {
        if (query.isBlank() || page < 1) return newSearchResponseList(emptyList(), false)
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val url = "$mainUrl/search?q=$q"
        // Search works like the lists: 20 per page, page 1 as HTML, later pages as JSON.
        val items = if (page == 1) cards(app.get(url).document, null) else jsonCards("$url&page=$page", null)
        return newSearchResponseList(items, items.size >= SEARCH_PAGE_SIZE)
    }

    private companion object {
        const val SORTS = 3
        const val PAGES_PER_LIST = 7
        const val PAGE_SIZE = 30
        const val SEARCH_PAGE_SIZE = 20
    }

    override val mainPage = browse.mainPage(rows.map { MainPageData(it.label, it.path) })

    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        browse.rowPage(request)?.let { return it }
        val row = rows.firstOrNull { it.path == request.data } ?: rows.first()
        val base = if (row.path.count { it == '/' } == 0) {
            "$mainUrl/filter/${row.path}/0-0-0"
        } else {
            "$mainUrl/filter/${row.path}"
        }
        val (items, hasNext) = listPage(base, page, row.type)
        return com.csasian.shared.CsMore.wrap(
            this,
            request,
            page,
            newHomePageResponse(request.name, items, hasNext = hasNext),
        )
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList = searchPage(query, page)

    private fun cards(document: Document, hint: TvType?): List<SearchResponse> =
        document.select("a[href^=/film/], a[href^=/tvseries/], a[href^=/anime/], a[href^=/varietyshow/], a[href^=/shortplay/], a[href^=/documentary/]").mapNotNull { link ->
            val box = link.closest("div.flex.flex-col.items-center")
                ?: link.closest(".topic-details-card") ?: link.parent()
            val image = link.selectFirst("img[src]") ?: box?.selectFirst("img[src]")
            val title = listOf(
                box?.selectFirst(".topic-details-title")?.text(),
                box?.selectFirst("span.text-white")?.text(),
                box?.selectFirst("span.font-bold")?.text(),
                image?.attr("alt")?.takeUnless { it.equals("video", true) || it.equals("vod", true) },
            ).firstOrNull { !it.isNullOrBlank() }?.trim() ?: return@mapNotNull null
            val remark = box?.select("span")?.lastOrNull()?.text().orEmpty()
            val type = hint ?: guessType(link.attr("href"), box?.text().orEmpty())
            newMovieSearchResponse(title, fixUrl(link.attr("href")), type) {
                posterUrl = image?.attr("src")?.let(::fixUrl)
                quality = getQualityFromString(remark)
            }
        }.distinctBy { it.url }

    override suspend fun load(url: String): LoadResponse {
        browse.load(url)?.let { return it }
        com.csasian.shared.CsMore.load(this, url)?.let { return it }
        val document = app.get(url.substringBefore('#')).document
        val html = document.html()
        val title = variable(html, "title").ifBlank {
            document.selectFirst(".topic-details-title, h1")?.text().orEmpty()
        }.ifBlank { throw ErrorLoadingException("找不到影片标题") }
        val poster = variable(html, "pic").takeIf { it.isNotBlank() }
        val plot = variable(html, "description").takeIf { it.isNotBlank() }
        val year = variable(html, "year").toIntOrNull()
        val tags = variable(html, "label").split(',').map { it.trim() }.filter { it.isNotBlank() }
        val actors = variable(html, "actor").split(',').map { it.trim() }.filter { it.isNotBlank() }
        val type = guessType(variable(html, "mtype"), tags.joinToString(" "))
        val sources = sourceGroups(html)
        if (sources.isEmpty()) throw ErrorLoadingException("没有播放线路")
        val count = sources.maxOf { it.second.size }
        val episodes = (0 until count).mapNotNull { index ->
            val matches = sources.mapNotNull { (source, list) -> list.getOrNull(index)?.let { "$source|${it.first}" } }
            val label = sources.firstNotNullOfOrNull { it.second.getOrNull(index)?.second } ?: return@mapNotNull null
            newEpisode(matches.joinToString(";;")) {
                name = label
                episode = Regex("\\d+").find(label)?.value?.toIntOrNull() ?: index + 1
            }
        }
        val cast = actors.take(20).map { ActorData(Actor(it)) }
        return if (type == TvType.Movie && episodes.size == 1) {
            newMovieLoadResponse(title, url, TvType.Movie, episodes.first().data) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = cast
            }
        } else {
            newTvSeriesLoadResponse(title, url, type, episodes) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = cast
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data)
        var found = false
        data.split(";;").forEach { entry ->
            val source = entry.substringBefore('|')
            val id = entry.substringAfter('|', "")
            if (id.isBlank()) return@forEach
            val stream = app.post("$mainUrl/source/", data = mapOf("id" to id), referer = "$mainUrl/").text.trim()
            if (stream.startsWith("http")) {
                callback(newExtractorLink(name, "Agoys · $source", stream, if (stream.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    referer = "$mainUrl/"
                    quality = Qualities.Unknown.value
                })
                found = true
            }
        }
        return found
    }

    private fun sourceGroups(html: String): List<Pair<String, List<Pair<String, String>>>> {
        val block = Regex("""var urlList = (\{.*?\});\s*var nowsid""", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1) ?: return emptyList()
        val names = Regex("""'source': \[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1)
            ?.let { Regex("'([^']*)'").findAll(it).map { m -> m.groupValues[1] }.toList() }.orEmpty()
        val groupsText = Regex("""'url_list': \[(.*)]\s*}""", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1)
            ?: return emptyList()
        val groups = Regex("""\[(\{.*?})]""", RegexOption.DOT_MATCHES_ALL).findAll(groupsText).map { group ->
            Regex("""'sid':\s*(\d+).*?'title':\s*'([^']*)'""", RegexOption.DOT_MATCHES_ALL)
                .findAll(group.groupValues[1]).map { it.groupValues[1] to it.groupValues[2] }.toList()
        }.toList()
        return groups.mapIndexedNotNull { index, list ->
            if (list.isEmpty()) null else (names.getOrNull(index) ?: "线路 ${index + 1}") to list
        }
    }

    private fun variable(html: String, name: String): String =
        Regex("""var\s+$name\s*=\s*'((?:\\'|[^'])*)'""").find(html)?.groupValues?.get(1)
            ?.replace("\\'", "'")?.replace("\\n", "\n").orEmpty()

    private fun guessType(vararg text: String): TvType {
        val value = text.joinToString(" ").lowercase()
        return when {
            value.contains("anime") || value.contains("动漫") -> TvType.Anime
            value.contains("documentary") || value.contains("纪录") -> TvType.Documentary
            value.contains("film") || value.contains("电影") -> TvType.Movie
            else -> TvType.TvSeries
        }
    }
}
