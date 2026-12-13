package com.asiaflix

import com.csasian.shared.CsBackup
import com.csasian.shared.CsBase64
import com.csasian.shared.CsCategories
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder

/**
 * Asiaflix (asiaflix.net) is an Angular site over its own JSON API, api.asiaflix.net/v1, which answers when a
 * request carries `x-access-control: web`:
 *  - /home: rows ("Latest Updates", "Top 10 Trending Shows", "K-Dramas", "Mainland China", "Thailand", "Japanese")
 *  - /drama/dynamic-fetch?type=latest updates&page=N and /drama/list?country=…&page=N: paged lists
 *    ({currentPage, hasNext, body: [show]})
 *  - /drama/search?q=…&page=N: search, same shape
 *  - /drama/detail?slug=…: a show with `episodes` [{number, type SUB|RAW, streamUrls: [{source, url}]}]
 *  - /drama/get-stream-url?value=base64(url, or the id for source "kisskh")&server=source:
 *    {sources: [{url, isM3U8, isTickCounter}], subtitles}. Its links go through the site's own proxy.
 * Show pages are /drama/{slug}, episodes /drama/{slug}/episode-{n}.
 */
class AsiaflixProvider : MainAPI() {
    override var mainUrl = "https://asiaflix.net"
    override var name = "Asiaflix"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val api = "https://api.asiaflix.net/v1"
    private val mapper = ObjectMapper()
    private val apiHeaders = mapOf(
        "x-access-control" to "web",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
    )

    // Rows named as the site names them: its home rows, then the other countries of its menu.
    override val mainPage = mainPageOf(
        "home:Latest Updates" to "Latest Updates",
        "home:Top 10 Trending Shows" to "Top 10 Trending Shows",
        "country:South Korea" to "K-Dramas",
        "country:China" to "Mainland China",
        "country:Thailand" to "Thailand",
        "country:Japan" to "Japanese",
        "country:Taiwan" to "Taiwan",
        "country:Hong Kong" to "Hong Kong",
        "country:Philippines" to "Philippines",
    )

    private suspend fun json(path: String, timeout: Long = 15L): JsonNode =
        mapper.readTree(app.get("$api$path", headers = apiHeaders, timeout = timeout).text)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        com.csasian.shared.CsMore.wrap(this, request, page, rowPage(page, request))

    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val latest = data == "home:Latest Updates"
        if (data.startsWith("home:") && (page == 1 || !latest)) {
            // Page 1 of "Latest Updates" comes with the home page; its further pages are the site's (slow) full list.
            if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
            val title = data.removePrefix("home:")
            val row = json("/home").firstOrNull { it["title"]?.asText() == title }
            return newHomePageResponse(request.name, cards(row?.get("data")), latest)
        }
        val res = when {
            latest -> json("/drama/dynamic-fetch?type=${enc("latest updates")}&page=$page&limit=30", timeout = 40L)
            else -> json("/drama/list?country=${enc(data.removePrefix("country:"))}&page=$page&limit=30")
        }
        return newHomePageResponse(request.name, cards(res["body"]), res["hasNext"]?.asBoolean() == true)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, more) = searchPage(query, page)
        return newSearchResponseList(items, more)
    }

    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val q = query.trim().ifEmpty { return emptyList<SearchResponse>() to false }
        val res = json("/drama/search?q=${enc(q)}&page=$page")
        return cards(res["body"]) to (res["hasNext"]?.asBoolean() == true)
    }

    private fun cards(list: JsonNode?): List<SearchResponse> =
        list?.mapNotNull { show ->
            val slug = show.text("slug") ?: return@mapNotNull null
            val title = show.text("name") ?: return@mapNotNull null
            if (CsCategories.isAdultTitle(title)) return@mapNotNull null
            val movie = show.text("type")?.contains("movie", true) == true
            newTvSeriesSearchResponse(title, "$mainUrl/drama/$slug", if (movie) TvType.Movie else TvType.AsianDrama) {
                posterUrl = csPoster(show.text("image") ?: show.text("coverImage"))
                year = show.text("releaseYear")?.toIntOrNull()
            }
        }.orEmpty().distinctBy { it.url }

    // ---------------------------------------------------------------- details

    private val details = java.util.concurrent.ConcurrentHashMap<String, JsonNode>()

    private suspend fun detail(slug: String): JsonNode =
        details[slug] ?: json("/drama/detail?slug=${enc(slug)}").also {
            if (it["slug"] == null) throw ErrorLoadingException("Show not found")
            details[slug] = it
        }

    private fun slugOf(url: String) = url.substringAfter("/drama/").substringBefore('/').substringBefore('?')

    override suspend fun load(url: String): LoadResponse =
        com.csasian.shared.CsMore.load(this, url) ?: loadShow(url).also { CsBackup.remember(this, it) }

    private suspend fun loadShow(url: String): LoadResponse {
        val slug = slugOf(url)
        details.remove(slug) // fresh episodes on every open
        val show = detail(slug)
        val title = show.text("name") ?: throw ErrorLoadingException("Title not found")
        val genres = show["genres"]?.mapNotNull { g -> g.text("name")?.replaceFirstChar { it.uppercase() } }.orEmpty()
            .filter { !CsCategories.isAdult(it) }
        val plot = show.text("description")
        val year = show.text("releaseYear")?.toIntOrNull()
        val status = when (show.text("status")?.lowercase()) {
            "ongoing" -> ShowStatus.Ongoing
            "completed" -> ShowStatus.Completed
            else -> null
        }
        val showUrl = "$mainUrl/drama/$slug"
        val eps = show["episodes"]?.toList().orEmpty().filter { (it["streamUrls"]?.size() ?: 0) > 0 }
        val episodes = eps.mapNotNull { ep ->
            val n = ep["number"]?.asDouble() ?: return@mapNotNull null
            val num = if (n % 1.0 == 0.0) n.toInt().toString() else n.toString()
            newEpisode("$showUrl/episode-$num") {
                name = ep.text("title") ?: "Episode $num" + if (ep.text("type") == "RAW") " (RAW)" else ""
                episode = n.toInt()
                addDate(ep.text("epUploadDate")?.take(10))
            }
        }.sortedBy { it.episode }
        if (episodes.isEmpty()) throw ErrorLoadingException("No episodes yet")
        val poster = csPoster(show.text("image"))
        val backdrop = csPoster(show.text("coverImage"))
        if (show.text("type")?.contains("movie", true) == true && episodes.size == 1) {
            return newMovieLoadResponse(title, url, TvType.Movie, episodes[0].data) {
                posterUrl = poster; backgroundPosterUrl = backdrop; this.plot = plot; this.year = year; tags = genres
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            posterUrl = poster
            backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            tags = genres
            showStatus = status
        }
    }

    // ---------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        loadOwnLinks(data, subtitleCallback, callback)
    }

    private suspend fun loadOwnLinks(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val slug = slugOf(data)
        val num = data.substringAfterLast("/episode-").toDoubleOrNull() ?: return false
        val ep = detail(slug)["episodes"]?.firstOrNull { it["number"]?.asDouble() == num } ?: return false
        val servers = ep["streamUrls"]?.toList().orEmpty()
        val subs = HashSet<String>()
        val found = coroutineScope {
            servers.map { s ->
                async {
                    val source = s.text("source") ?: return@async false
                    val url = s.text("url")?.let { if (it.startsWith("//")) "https:$it" else it }
                    val value = if (source == "kisskh") s.text("id") ?: url else url
                    value ?: return@async false
                    // Newer shows play in one embedded player that the site's lookup doesn't answer for.
                    if (url != null && EMBED.containsMatchIn(url)) {
                        return@async runCatching { embedLinks(url, subtitleCallback, callback, subs) }.getOrDefault(false)
                    }
                    // The site's own lookup gives a direct stream; the embed pages themselves are the fallback.
                    val res = runCatching {
                        json("/drama/get-stream-url?value=${enc(CsBase64.encode(value.toByteArray()))}&server=${enc(source)}", timeout = 10L)
                    }.getOrNull()
                    var any = false
                    res?.get("sources")?.forEach { src ->
                        val link = src.text("url")?.takeIf { it.startsWith("http") } ?: return@forEach
                        if (src["isTickCounter"]?.asBoolean() == true) return@forEach
                        val m3u8 = src["isM3U8"]?.asBoolean() == true || link.contains(".m3u8")
                        callback(
                            newExtractorLink(name, "$name ${label(source)}", link, if (m3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                                quality = Qualities.Unknown.value
                                referer = "$mainUrl/"
                            },
                        )
                        any = true
                    }
                    res?.get("subtitles")?.forEach { sub ->
                        val file = sub.text("src") ?: sub.text("url") ?: sub.text("file") ?: return@forEach
                        if (synchronized(subs) { subs.add(file) }) {
                            subtitleCallback(newSubtitleFile(sub.text("label") ?: sub.text("lang") ?: "English", file))
                        }
                    }
                    if (!any && url != null && url.startsWith("http")) {
                        any = runCatching { loadExtractor(url, "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)
                    }
                    any
                }
            }.awaitAll()
        }
        return found.any { it }
    }

    /**
     * The embedded player (…/player_embed.php?episode=N): its page names the subtitle list (`subApi`), and
     * /player_source.php?episode=N answers {ok, src, list: [HLS on two CDNs]}. Both want the player as Referer.
     */
    private suspend fun embedLinks(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        subs: HashSet<String>,
    ): Boolean {
        val episode = EMBED.find(url)?.groupValues?.get(1) ?: return false
        val origin = Regex("""^https?://[^/]+""").find(url)?.value ?: return false
        val headers = mapOf("Referer" to url, "Origin" to origin)
        val page = app.get(url, headers = mapOf("Referer" to "$mainUrl/"), timeout = 15L).text
        val res = mapper.readTree(
            app.get("$origin/player_source.php?episode=$episode", headers = headers + ("Accept" to "application/json"), timeout = 15L).text,
        )
        if (res["ok"]?.asBoolean() != true) return false
        val list = (res["list"]?.mapNotNull { it.asText().takeIf { u -> u.startsWith("http") } }.orEmpty() +
            listOfNotNull(res.text("src"))).distinct()
        list.forEachIndexed { i, link ->
            callback(
                newExtractorLink(name, "$name Player" + if (i > 0) " ${i + 1}" else "", link, ExtractorLinkType.M3U8) {
                    quality = Qualities.Unknown.value
                    referer = "$origin/"
                },
            )
        }
        Regex("""subApi\s*=\s*"([^"]+)"""").find(page)?.groupValues?.get(1)?.replace("\\/", "/")?.let { api ->
            runCatching {
                mapper.readTree(app.get(api, headers = headers, timeout = 10L).text).forEach { sub ->
                    val file = sub.text("url") ?: return@forEach
                    if (synchronized(subs) { subs.add(file) }) {
                        val lang = sub.text("lang") ?: "en"
                        subtitleCallback(newSubtitleFile(if (lang.startsWith("en", true)) "English" else lang, file))
                    }
                }
            }
        }
        return list.isNotEmpty()
    }

    private fun label(source: String) = source.replaceFirstChar { it.uppercase() }

    companion object {
        private val EMBED = Regex("""/player_embed\.php\?episode=(\d+)""")
    }

    private fun JsonNode.text(field: String): String? =
        this[field]?.takeIf { !it.isNull && !it.isContainerNode }?.asText()?.trim()?.takeIf { it.isNotEmpty() }
}
