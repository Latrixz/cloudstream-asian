package com.kpkuang

import com.csasian.shared.csPoster
import android.util.Base64
import android.util.Log
import com.csasian.shared.CsAdStrip
import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsMacCms
import com.csasian.shared.CsQuality
import com.csasian.shared.CsSearch
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 看片狂人 (www.kpkuang.us) runs MacCMS with its own "kpkuangloop" template (since 2026-12) behind Cloudflare.
 *  - lists:   cards are `article.al-card` in `section`s headed by an h2. A leaf type's page
 *             (/vodtype/{id}/?page=N) has a "最新…" section of 48 cards that pages; parent types (电影, 剧集,
 *             短剧) show 8 cards per sub-category; /label/news.html is one page of recent updates.
 *  - search:  the site's own instant-search API, kpdata.flixfiend.top/esearch/index?kw= (JSONP whose
 *             "js" field is base64 JSON); the /vodsearch/ page is behind the Cloudflare challenge.
 *  - detail:  /voddetail/{id}.html ; each line is a `div.al-episode-line` (data-provider = line id,
 *             data-label = its name) with `a.al-episode` links to /vodplay/{id}-{sid}-{nid}.html.
 *  - player:  /vodplay/{id}-{sid}-{nid}.html?embed=1 carries a JSON config whose "url" is the stream
 *             (engine "hls"); engine "iframe" lines wrap another player and are used only when it is
 *             handed a playlist address. Trial minutes (paid content) are never used.
 * Lines marked "VIP解析" re-play paid platforms (Tencent/iQiyi/Youku/Bilibili) and the "超清XX线" lines are
 * third-party embed hosts: neither is used. Type 26 ("考驾照") is the site's adult category and is excluded.
 * Most supply networks splice ad clips into their playlists; shared/CsAdStrip.kt removes what it can and
 * every playlist is checked before it is offered, so feeds that still carry ads are ranked last.
 */
class KpkuangProvider : MainAPI() {
    override var mainUrl = "https://www.kpkuang.us"
    override var name = "看片狂人 Kpkuang"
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
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
    private val pageHeaders get() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
    private val jsonMapper = ObjectMapper()

    /** Row data: "{path}|{section heading}" — the cards under that heading on that page ("*": every section). */
    /**
     * Category browsing (shared/CsBrowse.kt) with the site's sub-categories, as its type pages list them.
     * Only /vodtype/ pages are open (the /vodshow/ 地区 / 年份 filters sit behind Cloudflare): a leaf type
     * pages through /vodtype/{id}/index-{n}.html, newest first; a parent type without a chosen
     * sub-category merges its sub-categories' pages. A keyword uses the site's search API, kept to the
     * section's types (one page).
     */
    private val site = CsMacCms.Site(
        CsMacCms.Custom { "" }, // URLs are built in [browse].
        types = listOf(
            CsMacCms.Type(
                "1", "电影",
                subtypes = listOf(
                    "6" to "动作片", "7" to "喜剧片", "8" to "爱情片", "9" to "科幻片", "10" to "恐怖片", "11" to "剧情片",
                    "12" to "战争片", "29" to "纪录片",
                ),
            ),
            CsMacCms.Type(
                "2", "剧集",
                subtypes = listOf(
                    "13" to "国产剧", "14" to "港剧", "15" to "日剧", "16" to "欧美剧", "23" to "韩剧", "22" to "越南剧",
                    "21" to "泰剧", "20" to "台剧",
                ),
            ),
            CsMacCms.Type("3", "综艺"),
            CsMacCms.Type("4", "动漫"),
            CsMacCms.Type(
                "37", "短剧",
                subtypes = listOf(
                    "36" to "爽文短剧", "39" to "现代都市", "40" to "脑洞悬疑", "41" to "年代穿越", "42" to "古装仙侠",
                    "43" to "反转爽剧", "44" to "女频恋爱", "45" to "成长逆袭",
                ),
            ),
        ),
        sorts = emptyList(),
    )

    private val browse = CsBrowse(this, name, site.sections) { id, filters, query, page ->
        val type = site.types.first { it.id == id }
        val chosen = filters[CsMacCms.TYPE]
        val leaves = when {
            chosen != null -> listOf(chosen)
            type.subtypes.isEmpty() -> listOf(id)
            else -> type.subtypes.map { it.first }
        }
        if (query.isNotBlank()) {
            if (page > 1) return@CsBrowse emptyList<SearchResponse>() to false
            val wanted = (leaves + if (chosen == null) listOf(id) else emptyList()).mapNotNull { it.toIntOrNull() }.toSet()
            return@CsBrowse searchHits(query).filter { it.second in wanted }.map { it.first } to false
        }
        val parts = coroutineScope {
            leaves.map { leaf -> async { runCatching { typePage(leaf.toInt(), page) }.getOrNull() } }.awaitAll().filterNotNull()
        }
        // Round-robin, so every sub-category shows up near the top.
        val merged = (0 until (parts.maxOfOrNull { it.first.size } ?: 0)).flatMap { i -> parts.mapNotNull { it.first.getOrNull(i) } }
        merged.distinctBy { it.url } to parts.any { it.second }
    }

    /** One page of a leaf type's list (/vodtype/{id}/?page={n}) and whether the pager goes on. */
    private suspend fun typePage(typeId: Int, page: Int): Pair<List<SearchResponse>, Boolean> {
        val path = if (page <= 1) "/vodtype/$typeId/" else "/vodtype/$typeId/?page=$page"
        val document = getPage("$mainUrl$path")
        // The page's newest-first list is the "最新…" section; the others are the same on every page.
        val list = sections(document).firstOrNull { heading(it).startsWith("最新") } ?: return emptyList<SearchResponse>() to false
        val items = cards(list, typeForId(typeId))
        val next = document.selectFirst("a[href=\"/vodtype/$typeId/?page=${page + 1}\"]") != null
        return items to (items.isNotEmpty() && next)
    }

    override val mainPage = browse.mainPage(listOf(
        "/label/news.html|*" to "最近更新",
        // The movie, series and short-drama pages show recent picks, then the newest of each genre.
        "/vodtype/1/|*" to "电影",
        "/vodtype/2/|*" to "剧集",
        // "最新": a leaf type's own newest-first list, which pages.
        "/vodtype/13/|最新" to "国产剧",
        "/vodtype/23/|最新" to "韩剧",
        "/vodtype/15/|最新" to "日剧",
        "/vodtype/16/|最新" to "欧美剧",
        "/vodtype/14/|最新" to "港剧",
        "/vodtype/3/|最新" to "综艺",
        "/vodtype/4/|最新" to "动漫",
        "/vodtype/37/|*" to "短剧",
    ).map { (data, label) -> MainPageData(label, data) })

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: com.csasian.shared.CsMore.wrap(this, request, page, mainPageOwn(page, request))

    // Categories SkyStream Dev shows itself (shared/CsCategories.kt); the engine finds these by name.
    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    private suspend fun mainPageOwn(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.substringBefore('|')
        val heading = request.data.substringAfter('|', "")
        val typeId = Regex("""^/vodtype/(\d+)/$""").find(path)?.groupValues?.get(1)?.toIntOrNull()
        if (heading == "最新" && typeId != null) {
            val (items, next) = typePage(typeId, page)
            Log.i(TAG, "row '${request.name}' ($path page $page): ${items.size} cards")
            return newHomePageResponse(request.name, items, next)
        }
        // The other rows are a single page.
        if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
        val document = getPage("$mainUrl$path")
        val section = if (heading == "*") document else sections(document).firstOrNull { heading(it) == heading } ?: document
        val items = cards(section, typeForPath(path))
        Log.i(TAG, "row '${request.name}' ($path): ${items.size} cards")
        return newHomePageResponse(request.name, items, false)
    }

    /** A page's sections of cards, each headed by an h2. */
    private fun sections(document: Document): List<Element> = document.select("section").filter { it.selectFirst(".heading h2") != null }

    /** A section's heading without its small print ("最新国产剧", not "最新国产剧 共 35,429 部"). */
    private fun heading(section: Element): String = section.selectFirst(".heading h2")?.ownText()?.trim().orEmpty()

    private fun cards(scope: Element, fallbackType: TvType?): List<SearchResponse> =
        scope.select("article.al-card").mapNotNull { it.toCard(fallbackType) }.distinctBy { it.url }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    /**
     * Also searches the title in Chinese when it was typed in another language (shared/CsSearch.kt). The
     * site's search API allows about one search every 1.5 seconds, so the lookup runs next to our own
     * search and then only the best two translated titles are searched, one after the other, within
     * five seconds; our own results come first.
     */
    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val names = async { runCatching { CsSearch.translations(query, lang) }.getOrDefault(emptyList()) }
        val own = searchHits(query).map { it.first }
        val extra = withTimeoutOrNull(TRANSLATED_MS) {
            names.await().take(MAX_TRANSLATED).flatMap { name ->
                runCatching { searchHits(name) }.getOrDefault(emptyList()).map { it.first }
                    .sortedByDescending { it.name.trim() == name }
            }
        }.orEmpty()
        (own + extra).distinctBy { it.url }
    }

    private val searchLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var lastSearchAt = 0L

    /**
     * The site's instant-search hits with their type ids. The API answers code 0 (no results) to
     * searches close together and then rate-limits, so searches (the translated titles too) go one at a
     * time, at least [SEARCH_GAP_MS] apart.
     */
    private suspend fun searchHits(query: String): List<Pair<SearchResponse, Int>> {
        val keyword = query.trim()
        // The API answers "too short" below 2 Chinese characters / 5 other characters.
        val chinese = keyword.count { it in '一'..'龥' }
        if (chinese < 2 && keyword.length < 5) return emptyList()
        val encoded = URLEncoder.encode(keyword, "UTF-8").replace("+", "%20")
        val body = searchLock.withLock {
            val wait = lastSearchAt + SEARCH_GAP_MS - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            try {
                app.get("$SEARCH_API?kw=$encoded&ts=${System.currentTimeMillis()}&callback=cb", headers = pageHeaders).text
            } finally {
                lastSearchAt = System.currentTimeMillis()
            }
        }
        val json = body.substringAfter('(', "").substringBeforeLast(')', "").ifBlank { body }
        val root = runCatching { jsonMapper.readTree(json) }.getOrNull() ?: return emptyList()
        if (root.path("code").asInt(0) != 1) {
            Log.i(TAG, "search '$keyword': no results (code=${root.path("code").asText()})")
            return emptyList()
        }
        val decoded = runCatching {
            String(Base64.decode(root.path("js").asText(""), Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return emptyList()
        val list = runCatching { jsonMapper.readTree(decoded) }.getOrNull() ?: return emptyList()
        val results = list.mapNotNull { hit ->
            hit.toSearchResult()?.let { it to hit.path("data").path("type_id").asInt(0) }
        }.distinctBy { it.first.url }
        Log.i(TAG, "search '$keyword': ${results.size}/${list.size()} results")
        return results
    }

    private fun JsonNode.toSearchResult(): SearchResponse? {
        val id = path("id").asText("").takeIf { it.all(Char::isDigit) && it.isNotEmpty() } ?: return null
        val data = path("data")
        val typeId = data.path("type_id").asInt(0)
        if (typeId == ADULT_TYPE) return null
        val title = data.path("vod_name").asText("").trim().ifBlank { return null }
        val poster = data.path("vod_imdb_poster").asText("").takeIf { it.startsWith("http") }
            ?: data.path("vod_pic").asText("").takeIf { it.isNotBlank() }?.let { imageUrl(it) }
            ?: data.path("vod_douban_cover").asText("").takeIf { it.isNotBlank() }?.let { imageUrl(it) }
        val year = data.path("vod_year").asText("").take(4).toIntOrNull()
        return searchResult(title, "$mainUrl/voddetail/$id.html", poster, typeForId(typeId), year, null)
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

    /**
     * Feeds checked as ad-free play untouched: some (闪电云/qqqrst) switch to a mirror host mid-episode, which
     * CsAdStrip's "foreign block" rule would cut out. Everything else goes through CsAdStrip.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? =
        if (synchronized(cleanFeeds) { extractorLink.url in cleanFeeds }) null else CsAdStrip.interceptor

    private val cleanFeeds = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            if (size >= 500) remove(first())
            return super.add(element)
        }
    }

    private suspend fun loadPage(url: String): LoadResponse {
        val detailUrl = url.substringBefore('#')
        val document = getPage(detailUrl)
        val title = document.selectFirst("h1#al-video-title")?.text()?.trim()?.ifBlank { null }
            ?: throw ErrorLoadingException("找不到影片标题")

        // Facts: year, area, category, length; then genres and the latest episode ("第720集").
        val factRows = document.select(".al-detail-facts > div").map { row -> row.select("span").map { it.text().trim() } }
        val facts = factRows.firstOrNull().orEmpty()
        val category = facts.firstOrNull { it in KNOWN_CATEGORIES || it == ADULT_LABEL }.orEmpty()
        if (category == ADULT_LABEL) throw ErrorLoadingException("此影片不可用")
        val year = facts.firstOrNull { Regex("""^\d{4}$""").matches(it) }?.toIntOrNull()
        val area = facts.firstOrNull { it.isNotBlank() && it != category && !Regex("""^\d{4}$""").matches(it) && !it.endsWith("分钟") }
        val minutes = facts.firstNotNullOfOrNull { Regex("""(\d+)\s*分钟""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val more = factRows.getOrNull(1).orEmpty()
        val genres = more.firstOrNull()?.split(',', '，', '/').orEmpty()
        val status = more.getOrNull(1)?.ifBlank { null }
        val tags = (listOf(category) + genres + listOfNotNull(area)).map { it.trim() }.filter { it.isNotBlank() }.distinct()

        val names = { heading: String, limit: Int ->
            document.select(".al-about-cast section").firstOrNull { it.selectFirst("h3")?.text()?.trim() == heading }
                ?.select(".al-cast-name")?.map { it.ownText().trim() }
                ?.filter { it.isNotBlank() }?.distinct()?.take(limit).orEmpty()
        }
        val actors = (names("主演", 20).map { ActorData(Actor(it)) } +
            names("导演", 3).map { ActorData(Actor(it), roleString = "导演") }).ifEmpty { null }

        val plot = document.selectFirst("p.al-about-plot")?.text()?.trim()?.ifBlank { null }
            ?: document.selectFirst("p.al-hero-plot")?.ownText()?.trim()?.ifBlank { null }
        val plotText = listOfNotNull(status?.let { "（$it）" }, plot).joinToString("\n").ifBlank { null }

        // "9.3 / 10" for 豆瓣, IMDb and TMDB.
        val ratings = document.select(".al-platform-ratings > div").associate {
            it.selectFirst("dt")?.text()?.trim().orEmpty() to
                it.selectFirst("dd")?.text()?.substringBefore('/')?.trim()?.toDoubleOrNull()
        }
        val score = (ratings["豆瓣"] ?: ratings["TMDB"] ?: ratings["IMDb"])?.takeIf { it > 0 }
        val posterImage: Element? = document.selectFirst(".al-detail-poster img")
        val poster = posterImage?.let { imageOf(it) }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.let { imageUrl(it) }

        val sources = parseSources(document)
        Log.i(TAG, "detail '$title' ($detailUrl): ${sources.size} usable servers " +
            sources.joinToString(prefix = "(", postfix = ")") { "${it.label}:${it.episodes.size}" })
        if (sources.isEmpty()) throw ErrorLoadingException("此影片暂无可用的免费线路")
        val canonical = canonicalEpisodes(sources)
        val baseType = typeForCategory(category)
        val isMovie = canonical.size == 1 && (baseType == TvType.Movie || baseType == null)
        val type = when {
            isMovie -> TvType.Movie
            baseType == null || baseType == TvType.Movie -> TvType.TvSeries
            else -> baseType
        }
        val recommended = recommendations(document, detailUrl)

        return if (isMovie) {
            newMovieLoadResponse(title, detailUrl, type, episodeData(detailUrl, canonical[0], movie = true)) {
                posterUrl = csPoster(poster)
                this.plot = plotText
                this.year = year
                this.tags = tags
                this.score = score?.let { Score.from10(it) }
                this.actors = actors
                this.duration = minutes
                this.recommendations = recommended
            }
        } else {
            val episodes = canonical.mapIndexed { position, entry ->
                newEpisode(episodeData(detailUrl, entry, movie = false)) {
                    name = episodeName(entry.name, position)
                    episode = position + 1
                }
            }
            newTvSeriesLoadResponse(title, detailUrl, type, episodes) {
                posterUrl = csPoster(poster)
                this.plot = plotText
                this.year = year
                this.tags = tags
                this.score = score?.let { Score.from10(it) }
                this.actors = actors
                this.duration = minutes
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
        // data = https://www.kpkuang.us/voddetail/{id}/#ep={normalized name}&nid={n}  (ep is empty for movies)
        val detailUrl = data.substringBefore('#')
        val params = data.substringAfter('#', "").split('&')
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val wanted = URLDecoder.decode(params["ep"].orEmpty(), "UTF-8")
        val wantedNid = params["nid"]?.toIntOrNull()

        val sources = parseSources(getPage(detailUrl))
        // One episode per server, matched by episode number/name (falling back to the same position).
        val targets = sources.mapNotNull { source ->
            val entry = if (wanted.isNotBlank()) {
                source.episodes.firstOrNull { normalizeEpisode(it.name) == wanted }
                    ?: source.episodes.firstOrNull { it.nid == wantedNid && !it.name.contains("全集") }
            } else {
                source.episodes.firstOrNull()
            }
            entry?.let { source to it }
        }.sortedBy { (source, _) -> lineRank(source.lineId) } // likely-good servers are tried first
        Log.i(TAG, "links for $detailUrl ep='$wanted' nid=$wantedNid: ${targets.size} servers to resolve")
        if (targets.isEmpty()) return false

        val permits = Semaphore(MAX_PARALLEL)
        val seenUrls = mutableSetOf<String>()
        val found = coroutineScope {
            targets.map { (source, entry) ->
                async {
                    val stream = permits.withPermit {
                        withTimeoutOrNull(SERVER_TIMEOUT_MS) { resolve(detailUrl, entry) }
                    }
                    if (stream == null) {
                        Log.i(TAG, "server '${source.label}' (${source.lineId}): no working stream")
                        return@async false
                    }
                    val isNew = synchronized(seenUrls) { seenUrls.add(stream.url) }
                    if (!isNew) return@async false
                    if (stream.feed == Feed.CLEAN) synchronized(cleanFeeds) { cleanFeeds.add(stream.url) }
                    Log.i(TAG, "server '${source.label}' (${source.lineId}): ${stream.feed} ${stream.url}")
                    val label = when (stream.feed) {
                        Feed.ADS -> "${source.label} (含广告)"
                        else -> source.label
                    }
                    callback(
                        newExtractorLink(
                            name,
                            "$name $label",
                            stream.url,
                            if (stream.url.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                        ) {
                            referer = "$mainUrl/"
                            // Ranking: clean feeds by resolution, then feeds whose ads were stripped, then the rest.
                            quality = when (stream.feed) {
                                Feed.CLEAN -> stream.quality
                                Feed.STRIPPED -> Qualities.P360.value
                                Feed.ADS -> Qualities.P240.value
                            }
                            headers = mapOf("User-Agent" to userAgent)
                        },
                    )
                    true
                }
            }.awaitAll().count { it }
        }
        Log.i(TAG, "links for $detailUrl ep='$wanted': $found working of ${targets.size}")
        return found > 0
    }

    private enum class Feed { CLEAN, STRIPPED, ADS }
    private data class Stream(val url: String, val feed: Feed, val quality: Int)

    /** Reads the stream URL from the play page and checks its playlist (reachable, ads, resolution). */
    private suspend fun resolve(detailUrl: String, entry: EpisodeEntry): Stream? = runCatching {
        val page = "$mainUrl/vodplay/${entry.vodId}-${entry.sid}-${entry.nid}.html"
        val html = app.get("$page?embed=1", headers = mapOf("User-Agent" to userAgent, "Referer" to page)).text
        // Trial minutes mean the line is for paying members: never used.
        val trys = Regex("""data-trys="(\d+)"""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val tryMinutes = Regex(""""try[A-Za-z]*"\s*:\s*(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (trys > 0 || tryMinutes > 0) return null
        val config = Regex("""(\{"mode".*?\})\s*</script>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            ?.let { runCatching { jsonMapper.readTree(it) }.getOrNull() } ?: return null
        // "hls": the stream itself; "iframe": another player, used only when it is handed a playlist.
        val url = config.path("url").asText("").trim().ifBlank {
            config.path("frameUrl").asText("").substringAfter("url=", "").trim()
        }
        if (!url.startsWith("http")) return null
        val path = url.substringBefore('?').lowercase()
        if (path.endsWith(".mp4")) return Stream(url, Feed.CLEAN, Qualities.Unknown.value)
        if (!path.endsWith(".m3u8")) return null
        checkPlaylist(url)
    }.getOrNull()

    private suspend fun checkPlaylist(url: String): Stream? {
        val streamHeaders = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
        var playlistUrl = url
        var text = app.get(url, headers = streamHeaders, timeout = PLAYLIST_TIMEOUT_S).text
        if (!text.trimStart().startsWith("#EXTM3U")) return null
        var height: Int? = null
        if (text.contains("#EXT-X-STREAM-INF")) {
            // Master playlist: follow the highest-bandwidth variant.
            val lines = text.lines().map { it.trim() }
            val variants = lines.mapIndexedNotNull { index, line ->
                if (!line.startsWith("#EXT-X-STREAM-INF")) return@mapIndexedNotNull null
                val uri = lines.drop(index + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: return@mapIndexedNotNull null
                val bandwidth = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val h = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                Triple(uri, bandwidth, h)
            }
            val best = variants.maxByOrNull { it.second } ?: return null
            height = best.third
            playlistUrl = URI(playlistUrl).resolve(best.first).toString()
            text = app.get(playlistUrl, headers = streamHeaders, timeout = PLAYLIST_TIMEOUT_S).text
            if (!text.trimStart().startsWith("#EXTM3U")) return null
        }
        if (!text.contains("#EXTINF")) return null
        // Only playlists that look ad-spliced are handed to CsAdStrip; the rest are clean as they are.
        val feed = when {
            !looksAdSpliced(text) -> Feed.CLEAN
            CsAdStrip.analyze(text, playlistUrl)?.let { !looksAdSpliced(it.text) } == true -> Feed.STRIPPED
            else -> Feed.ADS
        }
        val quality = when {
            height == null -> Qualities.Unknown.value
            height >= 1000 -> Qualities.P1080.value
            height >= 700 -> Qualities.P720.value
            else -> Qualities.Unknown.value // keeps every clean feed above the ad-stripped ones
        }
        return Stream(url, feed, quality)
    }

    /**
     * An ad clip is a short discontinuity block (≤ 30 s) inside a long programme (blocks of minutes),
     * or a segment from an ad folder. Playlists split evenly into short blocks are not ad-spliced.
     */
    private fun looksAdSpliced(text: String): Boolean {
        if (Regex("""/(adjump|ads?)/""").containsMatchIn(text)) return true
        if (!text.contains("#EXT-X-DISCONTINUITY")) return false
        val blocks = mutableListOf(0.0)
        text.lineSequence().map { it.trim() }.forEach { line ->
            when {
                line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") ->
                    blocks.add(0.0)
                line.startsWith("#EXTINF:") ->
                    blocks[blocks.lastIndex] += line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
            }
        }
        val real = blocks.filter { it > 0.0 }
        return real.size > 1 && real.any { it >= 120.0 } && real.any { it <= 30.0 }
    }

    /** Lower first. Line ids come from the detail page's `a.line-select[data-lineid]`. */
    private fun lineRank(lineId: String): Int = when (lineId) {
        // No ad splicing seen.
        "ukm3u8", "hnm3u8", "jinyingm3u8", "sdm3u8", "rym3u8", "wjm3u8" -> 0
        // Ad clips that CsAdStrip removes.
        "1080zyk", "dyttplay", "ffm3u8", "moduplay", "ikunyun", "360zy", "iqyplay", "bfzym3u8" -> 1
        // Hosts often unreachable outside mainland China.
        "huyaplay", "hohuplay", "subplay", "gsm3u8", "xlm3u8", "suoniplay" -> 3
        else -> 2
    }

    /** The detail page's related titles (its cards; same page, no extra request). */
    private fun recommendations(document: Document, detailUrl: String): List<SearchResponse> = runCatching {
        cards(document, null)
            .filter { it.url != detailUrl && it.url != detailUrl.replace(Regex("""/voddetail/(\d+)/$"""), "/voddetail/$1.html") }
            .distinctBy { it.url }
            .take(MAX_RECOMMENDATIONS)
    }.getOrDefault(emptyList())

    /** Backs off and retries when the site answers a burst (e.g. all home rows at once) with 429/503. */
    private suspend fun getPage(url: String): Document {
        repeat(2) { attempt ->
            val response = app.get(url, headers = pageHeaders)
            if (response.code != 429 && response.code != 503) return response.document
            delay(1500L * (attempt + 1))
        }
        return app.get(url, headers = pageHeaders).document
    }

    private data class EpisodeEntry(val name: String, val vodId: String, val sid: Int, val nid: Int)
    private data class Source(val label: String, val lineId: String, val episodes: List<EpisodeEntry>)

    private fun parseSources(document: Document): List<Source> =
        document.select("div.al-episode-line").mapNotNull { line ->
            val label = line.attr("data-label").trim()
            val lineId = line.attr("data-provider").trim()
            if (!usableLine(label, lineId)) return@mapNotNull null
            val episodes = line.select("a.al-episode[href*=/vodplay/]").mapNotNull { link ->
                val match = Regex("""/vodplay/(\d+)-(\d+)-(\d+)\.html""").find(link.attr("href"))
                    ?: return@mapNotNull null
                val (vodId, sid, nid) = match.destructured
                EpisodeEntry(link.text().trim(), vodId, sid.toInt(), nid.toInt())
            }.distinctBy { it.nid }.distinctBy { normalizeEpisode(it.name) }
            if (episodes.isEmpty()) null else Source(label.ifBlank { "线路 ${episodes[0].sid}" }, lineId, episodes)
        }

    /** Free HLS lines only: no "VIP解析" (paid platforms) and no third-party embed hosts. */
    private fun usableLine(label: String, lineId: String): Boolean {
        if (label.contains("VIP", ignoreCase = true) || label.contains("解析")) return false
        // A line can name several hosts ("bys,dara,aby,mixdrop").
        if (lineId.split(',').any { it.trim() in EMBED_LINES }) return false
        if (Regex("""^超清.{1,4}线$""").matches(label) || label == "超清线路") return false
        return true
    }

    /** The episode list most servers agree on (ties: the longer one). */
    private fun canonicalEpisodes(sources: List<Source>): List<EpisodeEntry> {
        val candidates = sources.filterNot { it.episodes.size == 1 && it.episodes[0].name.contains("全集") }
            .ifEmpty { sources }
        val size = candidates.groupingBy { it.episodes.size }.eachCount()
            .maxWithOrNull(compareBy<Map.Entry<Int, Int>>({ it.value }, { it.key }))!!.key
        return candidates.first { it.episodes.size == size }.episodes
    }

    private fun episodeData(detailUrl: String, entry: EpisodeEntry, movie: Boolean): String {
        // Movie servers name their single entry differently (HD中字 / 正片 / 720P), so movies match by position.
        val ep = if (movie) "" else URLEncoder.encode(normalizeEpisode(entry.name), "UTF-8")
        return "$detailUrl#ep=$ep&nid=${entry.nid}"
    }

    /** "第01集" / "01" / "EP1" / "S1_EP1" -> "1". */
    private fun normalizeEpisode(name: String): String {
        val trimmed = name.trim()
        Regex("""^S\d+[_\s-]*E(?:P)?\s*0*(\d+)$""", RegexOption.IGNORE_CASE).find(trimmed)?.let {
            return it.groupValues[1]
        }
        Regex("""^(?:第|EP?\s*)?\s*0*(\d+)\s*[集话話期]?$""", RegexOption.IGNORE_CASE).find(trimmed)?.let {
            return it.groupValues[1]
        }
        return trimmed
    }

    private fun episodeName(raw: String, position: Int): String {
        val normalized = normalizeEpisode(raw)
        return when {
            normalized.isBlank() -> "第 ${position + 1} 集"
            normalized.all { it.isDigit() } -> "第 $normalized 集"
            else -> raw.trim()
        }
    }

    private fun typeForId(id: Int): TvType = when (id) {
        in MOVIE_TYPES -> TvType.Movie
        4 -> TvType.Anime
        in SHORT_DRAMA_TYPES -> TvType.AsianDrama
        else -> TvType.TvSeries
    }

    private fun typeForPath(path: String): TvType? =
        Regex("""/vodtype/(\d+)/""").find(path)?.groupValues?.get(1)?.toIntOrNull()?.let { typeForId(it) }

    private fun typeForCategory(name: String): TvType? = when (name) {
        "电影", "动作片", "喜剧片", "爱情片", "科幻片", "恐怖片", "剧情片", "战争片", "纪录片", "卡通片", "动画片" -> TvType.Movie
        "动漫" -> TvType.Anime
        "短剧", "爽文短剧", "现代都市", "脑洞悬疑", "年代穿越", "古装仙侠", "反转爽剧", "女频恋爱", "成长逆袭", "有声动漫" ->
            TvType.AsianDrama
        "" -> null
        else -> TvType.TvSeries
    }

    /** Site images: relative /upload paths and the old kpkuang.one domain go to [mainUrl]; Douban via the site's proxy. */
    private fun imageUrl(raw: String): String {
        val url = raw.trim()
        return when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("http") -> {
                val host = runCatching { URI(url).host }.getOrNull().orEmpty()
                when {
                    host.endsWith("doubanio.com") -> "https://dpic.flixfiend.top/" + url.substringAfter("://")
                    host.startsWith("www.kpkuang.") || host.startsWith("kpkuang.") ->
                        mainUrl + url.substringAfter(host)
                    else -> url
                }
            }
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
    }

    /**
     * A card: `a.al-card-title` (title and link), the year and area in `.tags .text-box`, the category in
     * `.tags .text`, the remark badge, and its pictures in the menu's data-video-card (portrait first).
     */
    private fun Element.toCard(fallbackType: TvType?): SearchResponse? {
        val link = selectFirst("a.al-card-title[href*=/voddetail/]") ?: return null
        val title = link.attr("title").trim().ifBlank { link.text().trim() }.ifBlank { return null }
        val category = selectFirst(".tags .text")?.text()?.trim().orEmpty()
        if (category == ADULT_LABEL) return null
        val year = select(".tags .text-box").map { it.text().trim() }.firstOrNull { Regex("""^\d{4}$""").matches(it) }?.toIntOrNull()
        val type = typeForCategory(category).takeIf { category in KNOWN_CATEGORIES } ?: fallbackType ?: TvType.TvSeries
        val remark = selectFirst(".al-remarks")?.text()?.trim()
        val cardImages = selectFirst("[data-video-card]")?.attr("data-video-card")
            ?.let { runCatching { jsonMapper.readTree(it).path("images") }.getOrNull() }
            ?.mapNotNull { it.asText("").takeIf { u -> u.isNotBlank() && "placeholder" !in u } }.orEmpty()
        val img: Element? = selectFirst("img")
        val poster: String? = cardImages.firstOrNull()?.let { imageUrl(it) } ?: img?.let { imageOf(it) }
        return searchResult(title, fixUrl(link.attr("href")), poster, type, year, CsQuality.from(remark))
    }

    /** A picture's address: lazy images keep it in data-src, and data-image-sources lists fallbacks. */
    private fun imageOf(img: Element): String? {
        img.attr("data-src").takeIf { it.isNotBlank() }?.let { return imageUrl(it) }
        img.attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { return imageUrl(it) }
        return img.attr("data-image-sources").takeIf { it.isNotBlank() }
            ?.let { runCatching { jsonMapper.readTree(it) }.getOrNull() }
            ?.firstOrNull { "placeholder" !in it.asText("") }?.asText()?.let { imageUrl(it) }
    }

    private fun searchResult(
        title: String,
        href: String,
        poster: String?,
        type: TvType,
        year: Int?,
        quality: SearchQuality?,
    ): SearchResponse =
        if (type == TvType.Movie) {
            newMovieSearchResponse(title, href, type) {
                posterUrl = csPoster(poster)
                this.year = year
                this.quality = quality
            }
        } else {
            newTvSeriesSearchResponse(title, href, type) {
                posterUrl = csPoster(poster)
                this.year = year
                this.quality = quality
            }
        }

    companion object {
        private const val TAG = "Kpkuang"
        private const val SEARCH_API = "https://kpdata.flixfiend.top/esearch/index"
        private const val ADULT_TYPE = 26
        private const val SEARCH_GAP_MS = 1_500L
        private const val TRANSLATED_MS = 5_000L
        private const val MAX_TRANSLATED = 2
        private const val ADULT_LABEL = "考驾照"
        private const val MAX_RECOMMENDATIONS = 18
        private const val MAX_PARALLEL = 3
        private const val SERVER_TIMEOUT_MS = 15_000L
        private const val PLAYLIST_TIMEOUT_S = 8L
        private val MOVIE_TYPES = setOf(1, 6, 7, 8, 9, 10, 11, 12, 29, 31)
        private val SHORT_DRAMA_TYPES = setOf(37, 36, 39, 40, 41, 42, 43, 44, 45, 46)
        private val EMBED_LINES = setOf(
            "qq", "youku", "bilibili", "qiyi", "iqiyi", "mgtv", "letv", "sohu", "pptv",
            "aby", "bys", "dara", "mixdrop", "dood", "streamtape",
        )
        private val KNOWN_CATEGORIES = setOf(
            "电影", "动作片", "喜剧片", "爱情片", "科幻片", "恐怖片", "剧情片", "战争片", "纪录片", "卡通片", "动画片",
            "连续剧", "国产剧", "港剧", "日剧", "欧美剧", "台剧", "泰剧", "越南剧", "韩剧", "海外剧", "综艺", "动漫",
            "短剧", "爽文短剧", "现代都市", "脑洞悬疑", "年代穿越", "古装仙侠", "反转爽剧", "女频恋爱", "成长逆袭", "有声动漫",
        )
    }
}
