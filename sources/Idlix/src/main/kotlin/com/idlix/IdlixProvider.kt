package com.idlix

import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.network.WebViewResolver
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Interceptor

/**
 * IDLIX (idlixku.com): films, series, anime and Korean dramas with Indonesian subtitles, all TMDB titles.
 *
 * Its catalogue is a JSON API (Cloudflare turns curl away but lets an app's HTTP client through):
 *  - /api/movies?page=&limit= and /api/series?page=&limit= (newest first; &country=KR, &genre={slug}),
 *    each {data:[…], pagination:{page, totalPages}};
 *  - /api/search?q= → {results:[{contentType, slug, title, posterPath, …}]};
 *  - /api/movies/{slug}; /api/series/{slug} (its seasons, and defaultSeason with episodes);
 *    /api/series/{slug}/season/{n} → {season:{episodes:[…]}}.
 *
 * Playing is guarded twice, on purpose: a gate ticket that unlocks after a countdown, and a Cloudflare robot
 * check (Turnstile, action "play") on every play; without the check the site answers 403 "Playback
 * verification required". This source never answers that check itself: on Play, IDLIX's own page opens in
 * a window ([PlayWindow]), the person presses Play and passes the check there, and the video the page then
 * loads is handed to CloudStream. Apps that can't show a page (SkyStream, StreamLah) can browse but not play.
 *
 * Title URLs are the site's own pages: {mainUrl}/movie/{slug}, {mainUrl}/series/{slug}; episode data is the
 * episode's page, {mainUrl}/series/{slug}/season/{n}/episode/{e}.
 */
class IdlixProvider : MainAPI() {
    override var mainUrl = "https://z4.idlixku.com"
    override var name = "IDLIX"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime)

    private val mapper = ObjectMapper()

    /**
     * The site's catalogue pages (/anime, /korean-drama, …), each one /api/browse filter, in the site's words.
     * /api/browse?page=&limit=&sort=latest|popular|rating|views|release&genre=&excludeGenre=&country=&language=
     * or &network={slug} (its /network/{slug} pages); answers {data: [title with contentType], pagination}.
     */
    private val catalogues = listOf(
        "anime" to ("Anime" to "genre=animation&country=JP&language=ja"),
        "korean-drama" to ("Korean Drama" to "genre=drama&country=KR&language=ko"),
        "chinese-drama" to ("Chinese Drama" to "genre=drama&country=CN&language=zh"),
        "japanese-drama" to ("Japanese Drama" to "genre=drama&excludeGenre=animation&country=JP&language=ja"),
        "thai-drama" to ("Thai Drama" to "genre=drama&country=TH&language=th"),
    )

    /** The site's Networks page, in its order: slug to name. */
    private val networks = listOf(
        "netflix" to "Netflix", "hbo" to "HBO", "prime-video" to "Prime Video", "disney-plus" to "Disney+",
        "apple-tv-plus" to "Apple TV+", "tencent-video" to "Tencent Video", "tvn" to "tvN", "iqiyi" to "iQIYI",
        "sbs" to "SBS", "mbc" to "MBC", "tv-tokyo" to "TV Tokyo", "kbs" to "KBS", "jtbc" to "JTBC", "fuji-tv" to "Fuji TV",
        "youku" to "Youku", "nbc" to "NBC", "tving" to "TVING", "paramount-plus" to "Paramount+", "mango-tv" to "Mango TV",
        "bbc" to "BBC", "wavve" to "Wavve", "fox" to "FOX", "peacock" to "Peacock", "cbs" to "CBS", "youtube" to "YouTube",
        "bilibili" to "bilibili", "showtime" to "Showtime", "cartoon-network" to "Cartoon Network", "starz" to "STARZ",
        "sky" to "Sky", "channel-4" to "Channel 4", "crunchyroll" to "Crunchyroll",
    )

    private val sorts = listOf(
        CsCategories.Option("latest", "Latest"), CsCategories.Option("popular", "Popular"),
        CsCategories.Option("rating", "Top Rated"), CsCategories.Option("views", "Most Viewed"),
        CsCategories.Option("release", "Release Date"),
    )

    /** Category browsing (shared/CsBrowse.kt): the catalogue pages, then Networks with the network as a filter. */
    private val browse = CsBrowse(
        this, name,
        catalogues.map { (slug, v) -> CsBrowse.Section(slug, v.first, sorts = sorts, english = v.first, glyph = if (slug == "anime") "🎌" else "🎬") } +
            CsBrowse.Section(
                "network", "Networks",
                filters = listOf(CsCategories.Filter("network", "Network", networks.map { (k, v) -> CsCategories.Option(k, v) })),
                sorts = sorts, english = "Networks", glyph = "📺",
            ),
    ) { id, filters, query, page ->
        if (query.isNotBlank()) {
            (if (page <= 1) search(query) else emptyList()) to false
        } else {
            val filter = if (id == "network") "network=${filters["network"] ?: networks.first().first}"
            else catalogues.firstOrNull { it.first == id }?.second?.second ?: ""
            browsePage("$filter&sort=${filters[CsCategories.SORT] ?: "latest"}", page)
        }
    }

    // The site's own home rows, then its catalogue pages. On CloudStream the Categories row comes first.
    override val mainPage = browse.mainPage(
        listOf(
            MainPageData("Recently Added Movies", "movies"),
            MainPageData("Recently Added Series", "series"),
        ) + catalogues.map { (_, v) -> MainPageData(v.first, "browse&${v.second}&sort=latest") },
    )

    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    /** One page of /api/browse with [query] (its filters and sort), and whether another follows. */
    private suspend fun browsePage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val o = json("/api/browse?page=$page&limit=36&$query")
        val items = o.get("data")?.mapNotNull { card(it, if (it.text("contentType") == "movie") "movie" else "series") } ?: emptyList()
        return items to (page < (o.get("pagination")?.get("totalPages")?.asInt(1) ?: 1))
    }

    private suspend fun json(path: String): JsonNode {
        val res = app.get(mainUrl + path, headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json", "Referer" to "$mainUrl/"), timeout = 30L)
        return runCatching { mapper.readTree(res.text) }.getOrNull()
            ?: throw ErrorLoadingException("IDLIX didn't answer (${res.code})")
    }

    // ---------------------------------------------------------------- lists

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        browse.rowPage(request)?.let { return it }
        if (request.data.startsWith("browse&")) {
            val (items, more) = browsePage(request.data.removePrefix("browse&"), page)
            return newHomePageResponse(HomePageList(request.name, items), more)
        }
        val kind = request.data.substringBefore('&')
        val extra = request.data.substringAfter('&', "").let { if (it.isEmpty()) "" else "&$it" }
        val o = json("/api/$kind?page=$page&limit=30$extra")
        val items = o.get("data")?.mapNotNull { card(it, if (kind == "movies") "movie" else "series") } ?: emptyList()
        val pages = o.get("pagination")?.get("totalPages")?.asInt(1) ?: 1
        return newHomePageResponse(HomePageList(request.name, items), page < pages)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().ifEmpty { return emptyList() }
        return json("/api/search?q=${URLEncoder.encode(q, "UTF-8")}").get("results")
            ?.mapNotNull { card(it, it.text("contentType")) } ?: emptyList()
    }

    private fun card(i: JsonNode, type: String?): SearchResponse? {
        val slug = i.text("slug") ?: return null
        val title = i.text("title") ?: return null
        val poster = csPoster(image(i.text("posterPath"), "w342"))
        return if (type == "movie") newMovieSearchResponse(title, "$mainUrl/movie/$slug", TvType.Movie) { posterUrl = poster }
        else newTvSeriesSearchResponse(title, "$mainUrl/series/$slug", TvType.TvSeries) { posterUrl = poster }
    }

    // ---------------------------------------------------------------- a title

    override suspend fun load(url: String): LoadResponse {
        browse.load(url)?.let { return it }
        val slug = url.trimEnd('/').substringAfterLast('/')
        val isMovie = "/movie/" in url
        val d = json(if (isMovie) "/api/movies/$slug" else "/api/series/$slug")
        val title = d.text("title") ?: throw ErrorLoadingException("Title not found")
        val year = (d.text("releaseDate") ?: d.text("firstAirDate"))?.take(4)?.toIntOrNull()
        val tags = d.get("genres")?.mapNotNull { it.text("name") }
        val score = d.text("voteAverage")?.toDoubleOrNull()
        val recs = runCatching {
            json(if (isMovie) "/api/movies/$slug/related" else "/api/series/$slug/related").let { r -> (r.get("data") ?: r).mapNotNull { card(it, it.text("contentType") ?: if (isMovie) "movie" else "series") } }
        }.getOrNull()
        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, "$mainUrl/movie/$slug") {
                posterUrl = csPoster(image(d.text("posterPath"), "w500"))
                backgroundPosterUrl = csPoster(image(d.text("backdropPath"), "w1280"))
                plot = d.text("overview")
                this.year = year
                this.tags = tags
                duration = d.get("runtime")?.asInt(0)?.takeIf { it > 0 }
                score?.let { this.score = Score.from10(it) }
                addImdbId(d.text("imdbId"))
                addTMDbId(d.text("tmdbId"))
                recommendations = recs
            }
        }
        // The default season comes with its episodes; the others are asked for one by one.
        val defaultSeason = d.get("defaultSeason")
        val numbers = d.get("seasons")?.mapNotNull { it.get("seasonNumber")?.asInt() }?.filter { it > 0 }?.sorted() ?: emptyList()
        val episodes = numbers.flatMap { n ->
            val season = if (defaultSeason?.get("seasonNumber")?.asInt() == n) defaultSeason
            else runCatching { json("/api/series/$slug/season/$n").get("season") }.getOrNull()
            season?.get("episodes")?.mapNotNull { e ->
                val number = e.get("episodeNumber")?.asInt() ?: return@mapNotNull null
                if (e.get("hasVideo")?.asBoolean(true) == false) return@mapNotNull null
                newEpisode("$mainUrl/series/$slug/season/$n/episode/$number") {
                    this.season = n
                    episode = number
                    name = e.text("name")
                    description = e.text("overview")
                    posterUrl = csPoster(image(e.text("stillPath"), "w300"))
                    runTime = e.get("runtime")?.asInt(0)?.takeIf { it > 0 }
                    addDate(e.text("airDate"))
                }
            } ?: emptyList()
        }
        val type = if (d.text("country") == "KR" || d.text("originalLanguage") in setOf("ko", "zh", "th", "ja")) TvType.AsianDrama else TvType.TvSeries
        return newTvSeriesLoadResponse(title, url, type, episodes) {
            posterUrl = csPoster(image(d.text("posterPath"), "w500"))
            backgroundPosterUrl = csPoster(image(d.text("backdropPath"), "w1280"))
            plot = d.text("overview")
            this.year = year
            this.tags = tags
            score?.let { this.score = Score.from10(it) }
            addImdbId(d.text("imdbId"))
            addTMDbId(d.text("tmdbId"))
            recommendations = recs
        }
    }

    // ---------------------------------------------------------------- playing

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data)
        // Saved episodes may name an older address of the site (z3.idlixku.com): play them at the current one.
        val data = Regex("""^https?://[^/]*idlixku\.com""").replace(data, mainUrl)
        // CloudStream: IDLIX's page in a window of ours. Elsewhere (StreamLah, SkyStream): the app's own browser,
        // through CloudStream's WebViewResolver; the app shows the page to the person if its check wants one.
        val got = (if (PlayWindow.canShow()) PlayWindow.watch(data) else inAppBrowser(data))
            ?: throw ErrorLoadingException("IDLIX gave no video: its countdown or robot check didn't finish")
        remember(got.video)
        got.subtitles.forEach { (label, url) -> subtitleCallback(newSubtitleFile(label, url)) }
        callback(
            newExtractorLink(name, "$name ${got.quality}".trim(), got.video, if (got.hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                referer = "$mainUrl/"
                headers = mapOf("User-Agent" to (got.headers["User-Agent"] ?: USER_AGENT))
            },
        )
        return true
    }

    /**
     * IDLIX's page loaded by the app (WebViewResolver), its Play pressed by a script, its requests watched: the
     * player service's playlist (…/config-{n}.json), then a few seconds for its subtitle (…/i18n/{lang}/….vtt).
     */
    private suspend fun inAppBrowser(page: String): PlayWindow.Got? {
        var playlist: String? = null
        var playlistAt = 0L
        val subtitles = LinkedHashMap<String, String>()
        val resolver = WebViewResolver(
            interceptUrl = Regex("""^never-matches$"""),
            additionalUrls = listOf(PLAYLIST, SUBTITLE, Regex("""/v/[^/]+/""")),
            script = PRESS_PLAY,
            // An advert (up to a minute) and, on some devices, a check the person answers: the app keeps
            // the unseen part shorter (StreamLah: 90 s) and gives the rest once the page is shown.
            timeout = 180_000L,
        )
        // No name of another browser for the page: Cloudflare's check fails a browser that says it is another
        // (WebKit on a Mac or iPhone calling itself Android Chrome), however the person answers it.
        resolver.resolveUsingWebView(page, "$mainUrl/", emptyMap(), "GET") { request ->
            val url = request.url.toString()
            val path = request.url.encodedPath
            when {
                PLAYLIST.containsMatchIn(path) && playlist == null -> { playlist = url; playlistAt = System.currentTimeMillis() }
                SUBTITLE.containsMatchIn(path) -> if (!subtitles.containsKey(url)) subtitles[url] = PlayWindow.label(url)
            }
            // Done once the subtitle is in, or a few seconds after the playlist (the video's own pieces keep coming).
            playlist != null && (subtitles.isNotEmpty() || System.currentTimeMillis() - playlistAt > 4000)
        }
        val video = playlist ?: return null
        return PlayWindow.Got(video, true, mapOf("User-Agent" to USER_AGENT), subtitles.entries.map { it.value to it.key })
    }

    /**
     * IDLIX's player service lists its child playlists and video pieces without the access token the page's
     * player adds to every request (?t=…&pm=browser); without it each answers 401. The token of a played
     * video is kept by its playlist's folder (/v/{video}/, earlier /v/{zone}/{video}/) and added to every request
     * under it that lacks one.
     */
    private val tokens = ConcurrentHashMap<String, String>()

    private fun remember(video: String) {
        val path = java.net.URI(video).rawPath.substringBeforeLast('/') + "/"
        if (!path.startsWith("/v/")) return
        video.substringAfter('?', "").takeIf { "t=" in it }?.let { tokens[path] = it }
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        val path = url.encodedPath
        val token = tokens.entries.filter { path.startsWith(it.key) }.maxByOrNull { it.key.length }?.value
        if (token == null || url.queryParameter("t") != null) chain.proceed(request)
        else {
            val query = listOfNotNull(url.encodedQuery?.ifEmpty { null }, token).joinToString("&")
            chain.proceed(request.newBuilder().url(url.newBuilder().encodedQuery(query).build()).build())
        }
    }

    // ---------------------------------------------------------------- bits

    private fun JsonNode.text(k: String): String? = get(k)?.takeIf { !it.isNull }?.asText()?.trim()?.ifEmpty { null }

    private fun image(path: String?, size: String) = path?.let { if (it.startsWith("http")) it else "https://image.tmdb.org/t/p/$size$it" }

    companion object {
        private val PLAYLIST = Regex("""/v/(?:[^/]+/)+config-\d+\.json$""")
        private val SUBTITLE = Regex("""\.vtt$""")
        /**
         * IDLIX's own Play button, pressed once (the script runs again and again while the page loads), and the
         * page's own videos (its advert first) started muted: where an app's hidden page doesn't play video by
         * itself (a Mac's and an iPhone's WebKit), the player otherwise waits on the advert for ever.
         */
        private const val PRESS_PLAY =
            "(function(){Array.prototype.forEach.call(document.querySelectorAll('video'),function(v){if(v.paused){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){})}});" +
                "if(window.__csPlay)return 'pressed';var b=document.querySelector('button[aria-label=\"Play\"]');if(!b)return 'waiting';window.__csPlay=1;b.click();return 'pressed'})()"
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
