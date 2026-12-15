package com.vegaplay

import com.csasian.shared.CsBackup
import com.csasian.shared.CsBase64
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder

/**
 * VegaPlay (vegaplay.im, run by VegaMovies) is a server-made site over IMDb ids:
 *  - lists: /?{filter}&page=N, 30 cards a page (<article class="poster-card" data-title data-year>
 *    <a class="poster-link" href="/watch/tt…|/series/tt…"><img src="{poster}">); filters type=movie|series,
 *    cat=latest, genre=, industry=, tag= (its "Categories": Netflix, Prime Video, …, South), lang=
 *  - /api/search.php?q=&per_page=&page=&{the same filters}: JSON {found, page, pages, items: [{title, watch,
 *    poster_sm, year, media_type, overview, genre_names, …}]}; with no words it lists a filter's titles
 *  - a movie: /watch/{imdb}; an episode: /series/{imdb}/s-NN/ep-NN (/series/{imdb} sends to one of them). The page
 *    holds window.__PA_PLAY__ = {item, streams: [{m3u8_url, languages, label}], rv: [mirror hosts]}, its addresses
 *    sealed: "pa!~" + base64url of the address XOR the page's __PA_SEAL_KEY__. A stream is HLS with every audio
 *    language and the subtitles inside; it wants the site as Referer, and each mirror serves the same paths.
 *    An episode page lists its season's episodes (<a class="ep" data-s data-ep href>) and a chip per season.
 */
class VegaplayProvider : MainAPI() {
    override var mainUrl = "https://vegaplay.im"
    override var name = "VegaPlay"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val mapper = ObjectMapper()
    private val headers get() = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")

    // The site's own menu words. Its sidebar counts are left off.
    private val genres = listOf(
        "drama" to "Drama", "action" to "Action", "thriller" to "Thriller", "crime" to "Crime", "comedy" to "Comedy",
        "adventure" to "Adventure", "romance" to "Romance", "mystery" to "Mystery", "science-fiction" to "Science Fiction",
        "action-adventure" to "Action & Adventure", "fantasy" to "Fantasy", "horror" to "Horror",
        "sci-fi-fantasy" to "Sci-Fi & Fantasy", "family" to "Family", "animation" to "Animation", "history" to "History",
        "war" to "War", "music" to "Music", "war-politics" to "War & Politics", "reality" to "Reality", "talk" to "Talk",
        "western" to "Western", "kids" to "Kids",
    )
    private val industries = listOf(
        "hollywood" to "Hollywood", "bollywood" to "Bollywood", "korean" to "Korean", "british" to "British",
        "japanese" to "Japanese", "chinese" to "Chinese", "bengali" to "Bengali",
    )
    private val platforms = listOf(
        "netflix" to "Netflix", "prime-video" to "Prime Video", "jiohotstar" to "JioHotstar", "zee5" to "ZEE5",
        "sonyliv" to "SonyLIV", "apple-tv" to "Apple TV+", "aha" to "Aha", "sun-nxt" to "Sun NXT", "south" to "South",
    )
    private val languages = listOf(
        "hi" to "Hindi", "en" to "English", "ta" to "Tamil", "te" to "Telugu", "ml" to "Malayalam", "kn" to "Kannada",
        "ko" to "Korean", "es" to "Spanish", "ja" to "Japanese", "mr" to "Marathi", "bn" to "Bengali", "fr" to "French",
        "de" to "German", "pa" to "Punjabi", "gu" to "Gujarati", "zh" to "Chinese", "it" to "Italian", "hu" to "Hungarian",
        "bho" to "Bhojpuri", "pt" to "Portuguese", "th" to "Thai", "id" to "Indonesian", "tr" to "Turkish",
        "nl" to "Dutch", "pl" to "Polish", "fi" to "Finnish", "eu" to "Basque",
    )

    private fun options(list: List<Pair<String, String>>) =
        listOf(CsCategories.Option("", "All")) + list.map { CsCategories.Option(it.first, it.second) }

    private val filters = listOf(
        CsCategories.Filter("genre", "Genres", options(genres)),
        CsCategories.Filter("industry", "Industry", options(industries)),
        CsCategories.Filter("tag", "Categories", options(platforms)),
        CsCategories.Filter("lang", "Languages", options(languages)),
    )

    /** Category browsing (shared/CsBrowse.kt): Movies and Series, each with the site's four filters. */
    private val browse = CsBrowse(
        this, name,
        listOf(
            CsBrowse.Section("movie", "Movies", filters = filters, english = "Movies", glyph = "🎬"),
            CsBrowse.Section("series", "Series", filters = filters, english = "Series", glyph = "📺"),
        ),
    ) { id, chosen, query, page ->
        val f = linkedMapOf("type" to id)
        for (k in listOf("genre", "industry", "tag", "lang")) chosen[k]?.takeIf { it.isNotBlank() }?.let { f[k] = it }
        apiPage(query.trim(), f, page)
    }

    // The site's home list, then its menu: Latest, Movies, Series, and its biggest industries.
    override val mainPage = browse.mainPage(
        listOf(
            MainPageData("Now playing", ""),
            MainPageData("Latest", "cat=latest"),
            MainPageData("Movies", "type=movie"),
            MainPageData("Series", "type=series"),
            MainPageData("Bollywood", "industry=bollywood"),
            MainPageData("South", "tag=south"),
            MainPageData("Hollywood", "industry=hollywood"),
            MainPageData("Korean", "industry=korean"),
            MainPageData("Netflix", "tag=netflix"),
        ),
    )

    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------------------------------------------------------------- lists

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        browse.rowPage(request)?.let { return it }
        val filter = request.data
        val path = "/?" + listOfNotNull(filter.ifEmpty { null }, if (page > 1) "page=$page" else null).joinToString("&")
        val html = app.get(mainUrl + path, headers = headers, timeout = 20L).text
        val more = html.contains("page=${page + 1}\"")
        return com.csasian.shared.CsMore.wrap(this, request, page, newHomePageResponse(request.name, cards(html), more))
    }

    private fun cards(html: String): List<SearchResponse> =
        CARD.findAll(html).mapNotNull { m ->
            val block = m.value
            val href = HREF.find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            val title = unescape(TITLE.find(block)?.groupValues?.get(1) ?: return@mapNotNull null)
            val series = href.startsWith("/series/")
            newMovieSearchResponse(title, mainUrl + href, if (series) TvType.TvSeries else TvType.Movie) {
                posterUrl = csPoster(IMG.find(block)?.groupValues?.get(1))
                year = YEAR.find(block)?.groupValues?.get(1)?.toIntOrNull()
            }
        }.distinctBy { it.url }.toList()

    override suspend fun quickSearch(query: String): List<SearchResponse> = searchPage(query, 1).first

    /** For apps that ask for search results once: the first [ONCE_PAGES] pages (48 titles each). */
    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val first = async { searchPage(query, 1) }
        val rest = (2..ONCE_PAGES).map { n -> async { runCatching { searchPage(query, n).first }.getOrDefault(emptyList()) } }
        val (items, more) = first.await()
        (items + if (more) rest.awaitAll().flatten() else { rest.forEach { it.cancel() }; emptyList() }).distinctBy { it.url }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, more) = searchPage(query, page)
        return newSearchResponseList(items, more)
    }

    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val q = query.trim().ifEmpty { return emptyList<SearchResponse>() to false }
        return apiPage(q, emptyMap(), page)
    }

    /** One page of the site's search: [query] (may be empty when a filter is given) within [filter]. */
    private suspend fun apiPage(query: String, filter: Map<String, String>, page: Int): Pair<List<SearchResponse>, Boolean> {
        val o = api(query, filter, page)
        val items = o["items"]?.mapNotNull { card(it) }.orEmpty()
        return items to (page < (o["pages"]?.asInt() ?: 1))
    }

    private suspend fun api(query: String, filter: Map<String, String>, page: Int, perPage: Int = 48): JsonNode {
        val extra = filter.entries.joinToString("") { "&${it.key}=${enc(it.value)}" }
        val res = app.get("$mainUrl/api/search.php?q=${enc(query)}&per_page=$perPage&page=$page$extra", headers = headers + ("Accept" to "application/json"), timeout = 20L)
        val o = runCatching { mapper.readTree(res.text) }.getOrNull()
        if (o == null || o["ok"]?.asBoolean() != true) throw ErrorLoadingException("VegaPlay didn't answer (${res.code})")
        return o
    }

    private fun card(i: JsonNode): SearchResponse? {
        val title = i.text("title") ?: return null
        val watch = i.text("watch") ?: return null
        val series = i.text("media_type") == "series" || watch.startsWith("/series/")
        return newMovieSearchResponse(title, mainUrl + watch, if (series) TvType.TvSeries else TvType.Movie) {
            posterUrl = csPoster(i.text("poster_sm") ?: i.text("poster"))
            year = i.text("year")?.toIntOrNull()
        }
    }

    // ---------------------------------------------------------------- a title

    override suspend fun load(url: String): LoadResponse {
        browse.load(url)?.let { return it }
        return com.csasian.shared.CsMore.load(this, url) ?: loadTitle(url).also { CsBackup.remember(this, it) }
    }

    private suspend fun loadTitle(url: String): LoadResponse {
        val imdb = IMDB.find(url)?.value ?: throw ErrorLoadingException("Title not found")
        val series = url.contains("/series/")
        if (!series) {
            val html = app.get("$mainUrl/watch/$imdb", headers = headers, timeout = 20L).text
            val item = play(html)?.get("item")
            val title = item?.text("title") ?: meta(html, "og:title")?.substringBefore(" (")?.substringBefore(" — ") ?: throw ErrorLoadingException("Title not found")
            val card = if (item?.text("overview") == null) infoOf(imdb, title) else null
            return newMovieLoadResponse(title, url, TvType.Movie, "$mainUrl/watch/$imdb") {
                posterUrl = csPoster(item?.text("poster") ?: card?.text("poster"))
                backgroundPosterUrl = csPoster(item?.text("cover") ?: card?.text("backdrop"))
                plot = item?.text("overview") ?: card?.text("overview")
                year = item?.text("release_date")?.take(4)?.toIntOrNull() ?: card?.text("year")?.toIntOrNull()
                tags = item?.get("categories")?.mapNotNull { it.asText()?.ifBlank { null } } ?: card?.get("genre_names")?.map { it.asText() }
                duration = item?.get("runtime_minutes")?.asInt()?.takeIf { it > 0 }
                addImdbId(imdb)
            }
        }
        val first = app.get("$mainUrl/series/$imdb/s-01/ep-01", headers = headers, timeout = 20L).text
        val item = play(first)?.get("item")
        val title = item?.text("show_title") ?: throw ErrorLoadingException("Title not found")
        // One page per season: the first page's chips name them.
        val seasons = SEASON.findAll(first).map { it.groupValues[1] to it.groupValues[2].toInt() }.distinctBy { it.second }.toList()
        val firstSeason = episodesOf(first).firstOrNull()?.season ?: 1
        val episodes = coroutineScope {
            seasons.map { (href, s) ->
                async {
                    if (s == firstSeason) episodesOf(first)
                    else runCatching { episodesOf(app.get(mainUrl + href, headers = headers, timeout = 20L).text) }.getOrDefault(emptyList())
                }
            }.awaitAll()
        }.flatten().ifEmpty { episodesOf(first) }.distinctBy { it.data }.sortedWith(compareBy({ it.season }, { it.episode }))
        if (episodes.isEmpty()) throw ErrorLoadingException("No episodes yet")
        // An episode page has the episode's overview; the series' own is on its search card.
        val card = infoOf(imdb, title)
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = csPoster(item.text("poster") ?: card?.text("poster"))
            backgroundPosterUrl = csPoster(card?.text("backdrop"))
            plot = card?.text("overview")
            year = card?.text("year")?.toIntOrNull()
            tags = card?.get("genre_names")?.map { it.asText() }
            addImdbId(imdb)
        }
    }

    /** The site's search card for the title: its overview, year, genres and backdrop. */
    private suspend fun infoOf(imdb: String, title: String): JsonNode? = runCatching {
        api(title, emptyMap(), 1, 24)["items"]?.firstOrNull { it.text("imdb_id") == imdb }
    }.getOrNull()

    private fun episodesOf(html: String): List<Episode> =
        EP.findAll(html).map { m ->
            val (s, e, href, body) = m.destructured
            newEpisode(mainUrl + href) {
                season = s.toInt()
                episode = e.toInt()
                name = EP_NAME.find(body)?.groupValues?.get(1)?.let(::unescape)?.trim()
                description = EP_PLOT.find(body)?.groupValues?.get(1)?.let(::unescape)?.trim()
                posterUrl = EP_STILL.find(body)?.groupValues?.get(1)
                runTime = EP_TIME.find(body)?.groupValues?.get(1)?.toIntOrNull()
            }
        }.toList()

    // ---------------------------------------------------------------- playing

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data)
        return CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
            val html = app.get(data, headers = headers, timeout = 20L).text
            val key = SEAL_KEY.find(html)?.groupValues?.get(1) ?: DEFAULT_SEAL_KEY
            val play = play(html) ?: return@loadLinks false
            val mirrors = play["rv"]?.mapNotNull { unseal(it.asText(), key)?.trimEnd('/')?.takeIf { m -> m.startsWith("http") } }.orEmpty()
            var any = false
            val streams = play["streams"]?.toList().orEmpty().ifEmpty { listOfNotNull(play["item"]) }
            streams.forEachIndexed { i, st ->
                val link = unseal(st.text("m3u8_url") ?: st.text("video_url") ?: return@forEachIndexed, key)
                    ?.takeIf { it.startsWith("http") } ?: return@forEachIndexed
                val langs = st["languages"]?.mapNotNull { it.text("name") }.orEmpty().joinToString(", ")
                val version = st.text("label") ?: st.text("version_slug") ?: if (streams.size > 1) "${i + 1}" else null
                val label = listOfNotNull(name, version, langs.ifEmpty { null }).joinToString(" · ")
                val host = Regex("""^https?://[^/]+""").find(link)?.value ?: return@forEachIndexed
                // The site names its playlists .css or .js (and its pieces .jpg): ffmpeg, which plays them on a
                // computer (mpv), then doesn't take them for HLS. An ending the server ignores tells it.
                val path = link.removePrefix(host).let { if ('?' in it) "$it&f=.m3u8" else "$it?f=.m3u8" }
                // The page's host first, then the same stream on each mirror the page names.
                (listOf(host) + mirrors.filter { it != host }).forEachIndexed { n, h ->
                    callback(
                        newExtractorLink(name, if (n == 0) label else "$label (mirror $n)", h + path, ExtractorLinkType.M3U8) {
                            quality = Qualities.Unknown.value
                            referer = "$mainUrl/"
                            headers = mapOf("User-Agent" to USER_AGENT, "Origin" to mainUrl)
                        },
                    )
                }
                any = true
            }
            any
        }
    }

    /** window.__PA_PLAY__ of a watch page. */
    private fun play(html: String): JsonNode? {
        val at = html.indexOf("window.__PA_PLAY__")
        if (at < 0) return null
        val start = html.indexOf('{', at)
        if (start < 0) return null
        return runCatching { mapper.factory.createParser(html.substring(start)).use { mapper.readTree<JsonNode>(it) } }.getOrNull()
    }

    /** "pa!~" + base64url(address XOR key) → the address; anything else as it is. */
    private fun unseal(text: String, key: String): String? = runCatching {
        if (!text.startsWith("pa!~")) return text
        val body = text.removePrefix("pa!~").replace('-', '+').replace('_', '/')
        val b = CsBase64.decode(body)
        val k = key.toByteArray(Charsets.UTF_8)
        val out = ByteArray(b.size)
        var i = 0
        while (i < b.size) { out[i] = (b[i].toInt() xor k[i % k.size].toInt()).toByte(); i++ }
        String(out, Charsets.UTF_8)
    }.getOrNull()

    // ---------------------------------------------------------------- bits

    private fun JsonNode.text(k: String): String? = get(k)?.takeIf { !it.isNull }?.asText()?.trim()?.ifEmpty { null }

    private fun meta(html: String, property: String): String? =
        Regex("""<meta (?:property|name)="${Regex.escape(property)}" content="([^"]*)"""").find(html)?.groupValues?.get(1)?.let(::unescape)?.ifBlank { null }

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&#039;", "'").replace("&#39;", "'").replace("&quot;", "\"")
        .replace("&lt;", "<").replace("&gt;", ">").trim()

    companion object {
        private const val ONCE_PAGES = 3
        private const val DEFAULT_SEAL_KEY = "pa4u-stream-seal-v1"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val CARD = Regex("""<article\s+class="poster-card".*?</article>""", RegexOption.DOT_MATCHES_ALL)
        private val HREF = Regex("""class="poster-link" href="([^"]+)"""")
        private val TITLE = Regex("""data-title="([^"]*)"""")
        private val YEAR = Regex("""data-year="(\d{4})"""")
        private val IMG = Regex("""<img\s+src="([^"]+)"""")
        private val IMDB = Regex("""tt\d+""")
        private val SEAL_KEY = Regex("""__PA_SEAL_KEY__\s*=\s*"([^"]+)"""")
        private val SEASON = Regex("""<a class="chip[^"]*"[^>]*?href="([^"]+)"[^>]*?data-s="(\d+)"""", RegexOption.DOT_MATCHES_ALL)
        private val EP = Regex(
            """<a class="ep[^"]*"\s+id="ep-\d+"\s+data-s="(\d+)" data-ep="(\d+)"\s+href="([^"]+)">(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val EP_NAME = Regex("""<h3>(?:<span class="ep-num">[^<]*</span>)?([^<]*)</h3>""")
        private val EP_PLOT = Regex("""<p>([^<]*)</p>""")
        private val EP_STILL = Regex("""background-image:url\('([^']+)'\)""")
        private val EP_TIME = Regex("""<div class="rt">(\d+)m</div>""")
    }
}
