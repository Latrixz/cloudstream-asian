package com.kubb

import com.csasian.shared.csPoster
import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsSearch

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder
import java.security.MessageDigest

class KubbProvider : MainAPI() {
    override var mainUrl = "https://www.kubb.tv"
    override var name = "酷播 Kubb"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Documentary,
    )

    private val listApi = "https://m10.kubb.tv/api"
    private val rankApi = "https://rankv21.kubb.tv/api"
    private val videoApi = "https://m10.kubb.tv/v3"
    private val browserUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    private val apiHeaders
        get() = mapOf(
            "User-Agent" to browserUserAgent,
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/",
        )

    /**
     * Category browsing (shared/CsBrowse.kt): our own category page on CloudStream, the app's own
     * category chips on SkyStream Dev. One page goes through the signed list/Search: genre as the
     * cid's last part, region, year, orderby, and the query as tags.
     */
    private val browse = CsBrowse.detailed(
        this,
        "酷播 Kubb",
        KubbCategories.sections,
        popularSort = KubbCategories.POPULAR_ORDER,
        hostedTiles = KubbCategories.HOSTED_TILES,
    ) { q ->
        val cid = "0,1,${q.section.id}" + (q.filters["genre"]?.let { ",$it" } ?: "")
        val result = listSearch(
            tags = q.query,
            cid = cid,
            order = q.sort ?: KubbCategories.DEFAULT_ORDER,
            page = q.page,
            region = q.filters["region"].orEmpty(),
            year = q.filters["year"].orEmpty(),
        )
        val items = result.result.filter { it.key.isNotBlank() && it.title.isNotBlank() }.distinctBy { it.key }
            .map { CsBrowse.Title(it.toSearchResponse(), subtitleOf(it)) }
        CsBrowse.Page(items, items.isNotEmpty() && q.page * PAGE_SIZE < result.recordcount, result.recordcount)
    }

    // The first row, "分类 Categories" (CloudStream only, see CsBrowse), has one card per section. After it,
    // the website's category pages: 热播 (orderby=2), 最新添加 (0), 最近更新 (1).
    override val mainPage = browse.mainPage(
        listOf(
            "3" to "电影",
            "4" to "电视剧",
            "5" to "综艺",
            "6" to "动漫",
            "7" to "纪录片",
            "8" to "短剧",
        ).flatMap { (category, label) ->
            listOfNotNull(
                "2" to "热播",
                "0" to "最新添加",
                // Films, documentaries and short dramas are added whole and rarely updated: there it was
                // the same list again (83-100% the same titles).
                ("1" to "最近更新").takeIf { category !in setOf("3", "7", "8") },
            ).map { (order, orderLabel) ->
                MainPageData("$label · $orderLabel", "$category:$order")
            }
        },
    )

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: com.csasian.shared.CsMore.wrap(this, request, page, mainPageOwn(page, request))

    private suspend fun mainPageOwn(page: Int, request: MainPageRequest): HomePageResponse {
        val category = request.data.substringBefore(':')
        val order = request.data.substringAfter(':', "2")
        val result = listSearch(tags = "", cid = "0,1,$category", order = order, page = page)
        return newHomePageResponse(
            request.name,
            result.result.map { it.toSearchResponse() },
            page * PAGE_SIZE < result.recordcount,
        )
    }

    // Categories SkyStream Dev shows itself (shared/CsCategories.kt); the engine finds these by name.
    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    private fun subtitleOf(item: ListItem): String = listOfNotNull(
        item.year.takeIf { it > 0 }?.toString(),
        item.lastName.trim().takeIf { it.isNotBlank() && !it.all(Char::isDigit) },
        item.score.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ $it" },
    ).joinToString(" · ")

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> = coroutineScope {
        if (query.isBlank()) return@coroutineScope emptyList<SearchResponse>() to false
        // Page 1 also searches the title in Chinese when it was typed in another language
        // ("The Untamed" → 陈情令; see shared/CsSearch.kt), in parallel; our own results come first.
        val translated = if (page == 1) async { CsSearch.extra(query, lang) { searchOwn(it, 1).first } } else null
        val (own, hasNext) = searchOwn(query, page)
        (own + translated?.await().orEmpty()).distinctBy { it.url } to hasNext
    }

    private suspend fun searchOwn(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val result = listSearch(tags = query.trim(), cid = "", order = "0", page = page)
        val items = result.result.distinctBy { it.key }.map { it.toSearchResponse() }
        return items to (page * PAGE_SIZE < result.recordcount && result.result.isNotEmpty())
    }

    private suspend fun listSearch(
        tags: String,
        cid: String,
        order: String,
        page: Int,
        region: String = "",
        year: String = "",
    ): SearchResult {
        val response = app.get(
            signed(
                "$listApi/list/Search",
                linkedMapOf(
                    "cinema" to "1",
                    "tags" to tags,
                    "page" to page.toString(),
                    "size" to PAGE_SIZE.toString(),
                    "orderby" to order,
                    "desc" to "1",
                    "cid" to cid,
                    "region" to region,
                    "year" to year,
                    "isserial" to "-1",
                    "isIndex" to "-1",
                    "isfree" to "-1",
                ),
            ),
            headers = apiHeaders,
        ).parsed<SearchApiResponse>()
        checkApi(response.data)
        return response.data?.info?.firstOrNull() ?: SearchResult()
    }

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    // A card of the "分类 Categories" row opens the category browser (first: it checks who is asking).
    override suspend fun load(url: String): LoadResponse =
        browse.load(url) ?: com.csasian.shared.CsMore.load(this, url) ?: loadPage(url).also { CsBackup.remember(this, it) }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // ▶ on a category's own page opens the category browser again.
        browse.reopen(data)
        return CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
            loadOwnLinks(data, isCasting, subtitleCallback, callback)
        }
    }

    private suspend fun loadPage(url: String): LoadResponse {
        val key = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        if (key.isBlank()) throw ErrorLoadingException("无效影片地址")

        val detailResponse = app.get(
            signed(
                "$videoApi/video/detail",
                linkedMapOf(
                    "ispath" to "false",
                    "cinema" to "1",
                    "device" to "1",
                    "player" to "CkPlayer",
                    "tech" to "HLS",
                    "country" to "HU",
                    "lang" to "cns",
                    "region" to "GL.",
                    "id" to key,
                ),
            ),
            headers = apiHeaders,
        ).parsed<DetailApiResponse>()
        checkApi(detailResponse.data)
        val video = detailResponse.data?.info?.firstOrNull()
            ?: throw ErrorLoadingException("影片不存在")

        val playlistResponse = app.get(
            signed(
                "$videoApi/video/languagesplaylist",
                linkedMapOf(
                    "cinema" to "1",
                    "vid" to video.key.ifBlank { key },
                    "lsk" to "1",
                    "taxis" to "1",
                    "cid" to video.cid,
                ),
            ),
            headers = apiHeaders,
        ).parsed<PlaylistApiResponse>()
        checkApi(playlistResponse.data)
        val allEpisodes = playlistResponse.data?.info?.firstOrNull()?.playList.orEmpty()
        val freeEpisodes = allEpisodes.filter { !it.isVip && it.key.isNotBlank() }
        if (freeEpisodes.isEmpty()) throw ErrorLoadingException("此影片没有可播放的非 VIP 片源")

        val type = typeFor(video.cid)
        val tags = (
            listOf(video.channel, video.regional, video.language) +
                video.videoType.split(',') + video.cidMapper.split(',')
            )
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val actors = video.stars.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(15)
            .map { ActorData(Actor(it)) } +
            video.directors.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(3)
                .map { ActorData(Actor(it), roleString = "导演") }
        val score = video.score.toDoubleOrNull()?.takeIf { it > 0 }?.let { Score.from10(it) }
        val basePlot = video.contxt.replace(Regex("<[^>]+>"), "").trim()
        val plotText = if (type != TvType.Movie && freeEpisodes.size < allEpisodes.size) {
            "（免费集数：${freeEpisodes.size}/${allEpisodes.size}，其余为 VIP）\n$basePlot"
        } else {
            basePlot
        }
        val year = video.postYear.toIntOrNull()
        val poster = fullImage(video.imgPath)
        val recommended = recommendations(video, key)

        return if (type == TvType.Movie) {
            newMovieLoadResponse(video.title, url, type, freeEpisodes.first().key) {
                posterUrl = csPoster(poster)
                plot = plotText
                this.year = year
                this.tags = tags
                this.score = score
                this.actors = actors
                this.recommendations = recommended
            }
        } else {
            // The site sorts names as text ("99" after "100"): by their own numbers, specials last.
            val ordered = freeEpisodes.sortedBy { ownNumber(it.name) ?: Int.MAX_VALUE }
            val numbers = episodeNumbers(ordered.map { it.name })
            val episodes = ordered.mapIndexed { position, episode ->
                newEpisode(episode.key) {
                    name = episodeName(episode.name, position)
                    this.episode = numbers[position]
                }
            }
            newTvSeriesLoadResponse(video.title, url, type, episodes) {
                posterUrl = csPoster(poster)
                plot = plotText
                this.year = year
                this.tags = tags
                this.score = score
                this.actors = actors
                this.recommendations = recommended
            }
        }
    }

    /**
     * The detail page's "相关视频" (rankv21 home/getRelativeVideo, size 10 like the site) followed by
     * "猜你喜欢" (List/GuessYouLike for the same category). Failures only drop the row.
     */
    private suspend fun recommendations(video: VideoDetail, key: String): List<SearchResponse> {
        val self = "$mainUrl/play/${video.key.ifBlank { key }}"
        // Both requests run in parallel; related videos come first, like on the site.
        return listOf(0, 1).amap { if (it == 0) relatedVideos(video) else guessYouLike(video.cid) }
            .flatten()
            .filter { it.url != self }
            .distinctBy { it.url }
            .take(MAX_RECOMMENDATIONS)
    }

    private suspend fun relatedVideos(video: VideoDetail): List<SearchResponse> = runCatching {
        val response = app.get(
            signed(
                "$rankApi/home/getRelativeVideo",
                linkedMapOf(
                    "cinema" to "1",
                    "cid" to video.cid,
                    "title" to video.title,
                    "size" to "10",
                    "set" to "1",
                    "id" to video.id,
                ),
            ),
            headers = apiHeaders,
        ).parsed<RelatedApiResponse>()
        val items: List<RelatedItem> = if (response.data?.code == 0) response.data.info.orEmpty().filterNotNull() else emptyList()
        items.mapNotNull { it.toSearchResponse() }
    }.getOrDefault(emptyList())

    private suspend fun guessYouLike(cid: String): List<SearchResponse> = runCatching {
        val response = app.get(
            signed("$listApi/List/GuessYouLike", linkedMapOf("cinema" to "1", "CID" to cid, "PageSize" to "35")),
            headers = apiHeaders,
        ).parsed<GuessApiResponse>()
        val items: List<ListItem> = if (response.data?.code == 0) response.data.info.orEmpty().filterNotNull() else emptyList()
        items.filter { it.key.isNotBlank() && it.title.isNotBlank() }.map { it.toSearchResponse() }
    }.getOrDefault(emptyList())

    // The API sometimes points at a small "...s.gif" variant that doesn't exist (HTTP 404);
    // the full-size file without the "s" is what the list API uses and always loads.
    private fun fullImage(raw: String): String? =
        raw.ifBlank { null }?.replace(Regex("""(/\d{15,})s(\.\w+)$"""), "$1$2")

    private suspend fun loadOwnLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // CloudStream turns plain episode data into a URL (https://www.kubb.tv/{key}), so keep only the key.
        val episodeKey = data.substringBefore('?').trimEnd('/').substringAfterLast('/')
        if (episodeKey.isBlank()) return false
        val response = app.get(
            signed(
                "$videoApi/video/play",
                linkedMapOf(
                    "cinema" to "1",
                    "id" to episodeKey,
                    "a" to "0",
                    "lang" to "cns",
                    "usersign" to "1",
                    "region" to "GL.",
                    "device" to "1",
                    "isMasterSupport" to "1",
                ),
            ),
            headers = apiHeaders,
        ).parsed<PlayApiResponse>()
        checkApi(response.data)
        val play = response.data?.info?.firstOrNull() ?: return false
        if (play.isPreView) return false

        // Only HLS entries are the real stream; the MP4 entry is a short placeholder clip.
        val streams = play.flvPathList
            .filter { it.isHls && it.result.isNotBlank() }
            .map { it.result }
            .distinct()
        val quality = play.customData?.v?.substringAfter(':', "")?.toIntOrNull() ?: Qualities.Unknown.value
        streams.forEachIndexed { index, stream ->
            callback(
                newExtractorLink(
                    name,
                    if (streams.size > 1) "$name ${index + 1}" else name,
                    signedStream(stream),
                    ExtractorLinkType.M3U8,
                ) {
                    // The CDN rejects requests that carry a Referer, but requires a browser User-Agent.
                    referer = ""
                    this.quality = quality
                    headers = mapOf("User-Agent" to browserUserAgent)
                },
            )
        }
        return streams.isNotEmpty()
    }

    /** "0268-0269" is 268; "SP01" has none. */
    private fun ownNumber(name: String): Int? = Regex("""^\d{1,8}""").find(name.trim())?.value?.toIntOrNull()

    /** The episodes' own numbers; their places where those are dates, repeat or are missing. Specials go on after the last. */
    private fun episodeNumbers(names: List<String>): List<Int> {
        val own = names.map { ownNumber(it) }
        val known = own.filterNotNull()
        if (known.isEmpty() || known.any { it !in 1..9999 } || known.distinct().size != known.size) return names.indices.map { it + 1 }
        var last = known.max()
        return own.map { it ?: ++last }
    }

    private fun episodeName(raw: String, position: Int): String {
        val trimmed = raw.trim()
        return when {
            trimmed.isBlank() -> "第 ${position + 1} 集"
            trimmed.all { it.isDigit() } -> "第 ${trimmed.toInt()} 集"
            else -> trimmed
        }
    }

    private fun typeFor(cid: String): TvType = when (cid.split(',').getOrNull(2)) {
        "3" -> TvType.Movie
        "6" -> TvType.Anime
        "7" -> TvType.Documentary
        else -> TvType.TvSeries
    }

    private fun checkApi(data: ApiStatus?) {
        if (data == null) throw ErrorLoadingException("API 无响应")
        if (data.code != 0) throw ErrorLoadingException(data.msg.ifBlank { "API 错误 ${data.code}" })
    }

    private fun ListItem.toSearchResponse(): SearchResponse {
        val loadUrl = "$mainUrl/play/$key"
        val type = typeFor(videoClassID)
        // No badge: vipResource is the PAID version's quality (e.g. 4K) while we play the free
        // version (often 480p), so showing it would promise a quality viewers don't get.
        val itemQuality: com.lagradost.cloudstream3.SearchQuality? = null
        return if (type == TvType.Movie) {
            newMovieSearchResponse(title, loadUrl, type) {
                posterUrl = csPoster(image.ifBlank { null })
                quality = itemQuality
            }
        } else {
            newTvSeriesSearchResponse(title, loadUrl, type) {
                posterUrl = csPoster(image.ifBlank { null })
                quality = itemQuality
            }
        }
    }

    private fun RelatedItem.toSearchResponse(): SearchResponse? {
        if (contxt.isBlank() || title.isBlank()) return null
        val loadUrl = "$mainUrl/play/$contxt"
        // Related items carry no category id; series have an episode count in lastName ("40集全").
        return if (isSerial || lastName.contains('集') || lastName.contains("更新")) {
            newTvSeriesSearchResponse(title, loadUrl, TvType.TvSeries) { posterUrl = csPoster(fullImage(imgPath)) }
        } else {
            newMovieSearchResponse(title, loadUrl, TvType.Movie) { posterUrl = csPoster(fullImage(imgPath)) }
        }
    }

    /**
     * Reproduces the website's request signature: vv = md5(pub & lowercase(query) & privateKey),
     * where pub is the current time in milliseconds and the private key is picked by pub % 8.
     */
    internal fun signed(base: String, params: Map<String, String>, now: Long = System.currentTimeMillis()): String {
        val all = LinkedHashMap(params).apply { put("v", "1") }
        val rawQuery = all.entries.joinToString("&") { "${it.key}=${it.value}" }
        val encodedQuery = all.entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value, "UTF-8").replace("+", "%20")}"
        }
        val publicKey = now.toString()
        val privateKey = PRIVATE_KEYS[(now % PRIVATE_KEYS.size).toInt()]
        val digest = MessageDigest.getInstance("MD5")
            .digest("$publicKey&${rawQuery.lowercase()}&$privateKey".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$base?$encodedQuery&vv=$digest&pub=$publicKey"
    }

    /** The video servers turn away (HTTP 403) a playlist whose address isn't signed, as the site's player signs it. */
    internal fun signedStream(url: String, now: Long = System.currentTimeMillis()): String {
        if ('?' !in url || "&vv=" in url) return url
        val publicKey = now.toString()
        val privateKey = PRIVATE_KEYS[(now % PRIVATE_KEYS.size).toInt()]
        val digest = MessageDigest.getInstance("MD5")
            .digest("$publicKey&${url.substringAfter('?').lowercase()}&$privateKey".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$url&vv=$digest&pub=$publicKey"
    }

    companion object {
        private const val PAGE_SIZE = 24
        private const val MAX_RECOMMENDATIONS = 16
        private val PRIVATE_KEYS = listOf(
            "version001", "vers1on001", "vers1on00i", "bersion001",
            "vcrsion001", "versi0n001", "versio_001", "version0o1",
        )
    }
}

interface ApiStatus {
    val code: Int
    val msg: String
}

data class SearchApiResponse(val ret: Int = 0, val data: SearchApiData? = null)

data class SearchApiData(
    override val code: Int = -1,
    override val msg: String = "",
    val info: List<SearchResult>? = null,
) : ApiStatus

data class SearchResult(
    val recordcount: Int = 0,
    val result: List<ListItem> = emptyList(),
)

data class ListItem(
    val key: String = "",
    val title: String = "",
    val image: String = "",
    val videoClassID: String = "",
    val vipResource: String = "",
    val year: Int = 0,
    val lastName: String = "",
    val score: String = "",
)

data class DetailApiResponse(val ret: Int = 0, val data: DetailApiData? = null)

data class DetailApiData(
    override val code: Int = -1,
    override val msg: String = "",
    val info: List<VideoDetail>? = null,
) : ApiStatus

data class VideoDetail(
    val id: String = "",
    val key: String = "",
    val title: String = "",
    val imgPath: String = "",
    val contxt: String = "",
    val cid: String = "",
    val channel: String = "",
    val videoType: String = "",
    val regional: String = "",
    val language: String = "",
    val score: String = "",
    @JsonProperty("post_Year") val postYear: String = "",
    val stars: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val cidMapper: String = "",
)

data class RelatedApiResponse(val ret: Int = 0, val data: RelatedApiData? = null)

data class RelatedApiData(
    val code: Int = -1,
    val msg: String = "",
    val info: List<RelatedItem?>? = null,
)

data class RelatedItem(
    val contxt: String = "",
    val title: String = "",
    val imgPath: String = "",
    val lastName: String = "",
    val isSerial: Boolean = false,
)

data class GuessApiResponse(val ret: Int = 0, val data: GuessApiData? = null)

data class GuessApiData(
    val code: Int = -1,
    val msg: String = "",
    val info: List<ListItem?>? = null,
)

data class PlaylistApiResponse(val ret: Int = 0, val data: PlaylistApiData? = null)

data class PlaylistApiData(
    override val code: Int = -1,
    override val msg: String = "",
    val info: List<Playlist>? = null,
) : ApiStatus

data class Playlist(val playList: List<PlaylistEpisode> = emptyList())

data class PlaylistEpisode(
    val key: String = "",
    val name: String = "",
    val isVip: Boolean = false,
)

data class PlayApiResponse(val ret: Int = 0, val data: PlayApiData? = null)

data class PlayApiData(
    override val code: Int = -1,
    override val msg: String = "",
    val info: List<PlayInfo>? = null,
) : ApiStatus

data class PlayInfo(
    val isPreView: Boolean = false,
    val customData: PlayCustomData? = null,
    val flvPathList: List<StreamPath> = emptyList(),
)

data class PlayCustomData(val v: String = "")

data class StreamPath(
    val isHls: Boolean = false,
    val result: String = "",
)
