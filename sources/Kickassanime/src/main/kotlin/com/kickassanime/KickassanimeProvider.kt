package com.kickassanime

import com.csasian.shared.CsBackup
import com.csasian.shared.CsCategories
import com.csasian.shared.CsSearch
import com.csasian.shared.csPoster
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * KickAssAnime (kaa.al; moved from kaa.lt in Dec 2026, whose redirect drops the query) is a Nuxt site over a JSON API on the same host:
 *  - lists:    /api/show/recent?type=all|sub|dub|chinese&page=N ("Latest Update"), /api/show/popular?page=N,
 *              /api/show/trending, /api/anime?page=N; items carry slug, title(_en), year, poster.hq
 *  - search:   POST /api/fsearch {"query","page"} → {result, maxPage}
 *  - show:     /api/show/{slug} (locales: ja-JP sub, en-US dub, zh-CN Chinese)
 *  - episodes: /api/show/{slug}/episodes?lang={locale}&page=N (100 a page; `ep=N` gives the page holding N)
 *  - episode:  /api/show/{slug}/episode/ep-{number}-{episode slug} → servers [{name, src}]
 *  - players:  krussdomi.com/cat-player/player?… is an Astro page whose props hold the stream
 *              ("manifest", HLS or DASH) and its subtitles. Streams and segments want
 *              `Origin: https://krussdomi.com`. VidStreaming's HLS has both the English and Japanese audio
 *              (sub and dub are one stream: switch the audio track); its segments are TS named .jpg.
 * Posters: /image/poster/{hq}.webp. Uncensored / Rx titles are left out.
 */
class KickassanimeProvider : MainAPI() {
    override var mainUrl = "https://kaa.al"
    override var name = "KickAssAnime CS"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val mapper = ObjectMapper()
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val apiHeaders get() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/", "Accept" to "application/json")

    // Rows named as the site names them ("Latest Update" with its ALL / SUB / DUB / CHINESE tabs).
    override val mainPage = mainPageOf(
        "show/recent?type=all" to "Latest Update",
        "show/trending" to "Trending",
        "show/popular" to "Popular Shows",
        "show/recent?type=dub" to "Latest Update · DUB",
        "show/recent?type=chinese" to "Latest Update · CHINESE",
        "anime" to "Anime",
    )

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        com.csasian.shared.CsMore.wrap(this, request, page, rowPage(page, request))

    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val json = api("${request.data}${sep}page=$page")
        val list = if (json.isArray) json else json["result"]
        val items = cards(list)
        // Trending is one page; the others page on (popular says how many).
        val more = when {
            request.data.contains("trending") -> false
            json["page_count"] != null -> page < json["page_count"].asInt()
            else -> items.isNotEmpty()
        }
        return newHomePageResponse(request.name, items, more)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    // Page 1 also searches the English title when the query is in another language (shared/CsSearch.kt).
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> =
        CsSearch.withExtra(query, page, lang) { q, p ->
            if (q.isBlank()) return@withExtra emptyList<SearchResponse>() to false
            val body = mapper.writeValueAsString(mapOf("query" to q.trim(), "page" to p))
                .toRequestBody("application/json".toMediaType())
            val json = mapper.readTree(app.post("$mainUrl/api/fsearch", headers = apiHeaders, requestBody = body).text)
            cards(json["result"]) to (p < (json["maxPage"]?.asInt() ?: 1))
        }

    // Remembers episodes and adds backup links from our other sources (see shared/CsBackup.kt).
    override suspend fun load(url: String): LoadResponse =
        com.csasian.shared.CsMore.load(this, url) ?: loadShow(url).also { CsBackup.remember(this, it) }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        loadOwnLinks(data, subtitleCallback, callback)
    }

    // ---------------------------------------------------------------- details

    private suspend fun loadShow(url: String): LoadResponse {
        val slug = url.substringBefore('#').trimEnd('/').substringAfterLast('/')
        val show = api("show/$slug")
        val title = show.text("title_en") ?: show.text("title") ?: throw ErrorLoadingException("Title not found")
        val poster = show["poster"]?.text("hq")?.let { "$mainUrl/image/poster/$it.webp" }
        val banner = show["banner"]?.text("hq")?.let { "$mainUrl/image/banner/$it.webp" }
        val locales = show["locales"]?.mapNotNull { it.asText() }.orEmpty()
        val lang = locales.firstOrNull { it == "ja-JP" } ?: locales.firstOrNull() ?: "ja-JP"
        val audio = listOfNotNull(
            "Japanese (English subtitles)".takeIf { "ja-JP" in locales },
            "English dub".takeIf { "en-US" in locales },
            "Chinese".takeIf { "zh-CN" in locales },
        ).joinToString(", ")
        val plot = listOfNotNull(show.text("synopsis"), audio.ifBlank { null }?.let { "Audio: $it" }).joinToString("\n\n")
        val tags = show["genres"]?.mapNotNull { it.asText() }?.filter { !CsCategories.isAdult(it) }.orEmpty()
        val year = show["year"]?.asInt()?.takeIf { it > 0 }
            ?: show.text("start_date")?.take(4)?.toIntOrNull()
        val movie = show.text("type") == "movie"

        val episodes = allEpisodes(slug, lang)
        if (episodes.isEmpty()) throw ErrorLoadingException("No episodes yet")
        if (movie && episodes.size == 1) {
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, episodes[0].data) {
                posterUrl = csPoster(poster)
                backgroundPosterUrl = csPoster(banner)
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
        return newTvSeriesLoadResponse(title, url, if (movie) TvType.AnimeMovie else TvType.Anime, episodes) {
            posterUrl = csPoster(poster)
            backgroundPosterUrl = csPoster(banner)
            this.plot = plot
            this.year = year
            this.tags = tags
            showStatus = when (show.text("status")) {
                "currently_airing" -> ShowStatus.Ongoing
                "finished_airing" -> ShowStatus.Completed
                else -> null
            }
        }
    }

    /** Every episode in [lang], all pages (fetched a few at a time). Data: {show URL}|{lang}|{episode string}. */
    private suspend fun allEpisodes(slug: String, lang: String): List<Episode> {
        val first = api("show/$slug/episodes?lang=$lang&page=1")
        val pages = first["pages"]?.mapNotNull { it["number"]?.asInt() }?.filter { it > 1 }.orEmpty()
        val gate = Semaphore(4)
        val rest = coroutineScope {
            pages.map { n -> async { gate.withPermit { runCatching { api("show/$slug/episodes?lang=$lang&page=$n") }.getOrNull() } } }.awaitAll()
        }
        return (listOf(first) + rest.filterNotNull()).flatMap { it["result"]?.toList().orEmpty() }.mapNotNull { ep ->
            val number = ep.text("episode_string") ?: ep["episode_number"]?.asText() ?: return@mapNotNull null
            newEpisode("$mainUrl/$slug|$lang|$number") {
                name = ep.text("title")?.takeIf { it.isNotBlank() && !it.equals("Episode $number", true) } ?: "Episode $number"
                episode = number.toIntOrNull()
                posterUrl = ep["thumbnail"]?.text("hq")?.let { "$mainUrl/image/thumbnail/$it.webp" }
                runTime = ep["duration_ms"]?.asLong()?.takeIf { it > 0 }?.let { (it / 60_000).toInt() }
            }
        }.distinctBy { it.data }
    }

    // ---------------------------------------------------------------- links

    private suspend fun loadOwnLinks(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parts = data.split('|')
        if (parts.size < 3) return false
        val (show, lang, number) = parts
        val slug = show.trimEnd('/').substringAfterLast('/')
        // The episode's own slug, from the list page that holds it.
        val page = api("show/$slug/episodes?lang=$lang&ep=${number.substringBefore('.')}")
        val epSlug = page["result"]?.firstOrNull { (it.text("episode_string") ?: it["episode_number"]?.asText()) == number }?.text("slug")
            ?: return false
        val episode = api("show/$slug/episode/ep-$number-$epSlug")
        val servers = episode["servers"]?.mapNotNull { s -> s.text("src")?.let { (s.text("name") ?: "Server") to it } }.orEmpty()
        if (servers.isEmpty()) return false

        val found = coroutineScope {
            servers.map { (server, src) -> async { runCatching { player(server, src) }.getOrNull() } }.awaitAll().filterNotNull()
        }
        val seenSubs = HashSet<String>()
        var any = false
        for (p in found) {
            p.subtitles.filter { seenSubs.add(it.second) }.forEach { (label, url) -> subtitleCallback(newSubtitleFile(label, url)) }
            any = true
            callback(
                newExtractorLink(name, "$name ${p.server}", p.manifest, if (p.dash) ExtractorLinkType.DASH else ExtractorLinkType.M3U8) {
                    quality = Qualities.P1080.value
                    headers = mapOf("Origin" to PLAYER_ORIGIN, "User-Agent" to userAgent)
                },
            )
        }
        return any
    }

    private class Player(val server: String, val manifest: String, val dash: Boolean, val subtitles: List<Pair<String, String>>)

    /** A cat-player page → its stream (only when the stream answers) and subtitles. */
    private suspend fun player(server: String, src: String): Player? {
        val page = app.get(src, headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")).text
        val props = Regex("""props="([^"]+)"""").findAll(page).map { unescape(it.groupValues[1]) }
            .firstOrNull { it.contains("\"manifest\"") } ?: return null
        val node = mapper.readTree(props)
        // Astro props are [type, value] pairs.
        val manifest = node["manifest"]?.get(1)?.asText()?.let(::fixAddress)?.takeIf { it.startsWith("http") } ?: return null
        val subs = node["subtitles"]?.get(1)?.mapNotNull { pair ->
            val s = pair.get(1) ?: return@mapNotNull null
            val url = s["src"]?.get(1)?.asText()?.let(::fixAddress)?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val label = s["name"]?.get(1)?.asText() ?: s["language"]?.get(1)?.asText() ?: "Subtitles"
            label to url
        }.orEmpty()
        // Leave out a stream that is gone (some DASH copies answer 404); read its audio tracks for the label.
        val text = runCatching {
            app.get(manifest, headers = mapOf("Origin" to PLAYER_ORIGIN, "User-Agent" to userAgent), timeout = 10L)
                .takeIf { it.code in 200..299 }?.text
        }.getOrNull() ?: return null
        val dash = manifest.substringBefore('?').endsWith(".mpd")
        val audio = Regex("""(?i)(?:TYPE=AUDIO[^\n]*LANGUAGE="|<AdaptationSet[^>]*contentType="audio"[^>]*lang=")([a-z-]+)""")
            .findAll(text).map { m ->
                val l = m.groupValues[1].lowercase()
                when {
                    l.startsWith("en") -> "en"
                    l.startsWith("ja") || l.startsWith("jp") -> "ja"
                    else -> l
                }
            }.toSet()
        val label = when {
            ("en" in audio) && ("ja" in audio) -> "$server · Sub & Dub (switch audio)"
            "en" in audio -> "$server · Dub"
            else -> server
        }
        return Player(label, manifest, dash, subs)
    }

    // ---------------------------------------------------------------- parsing

    private fun cards(list: JsonNode?): List<SearchResponse> =
        list?.mapNotNull { item ->
            val slug = item.text("slug") ?: return@mapNotNull null
            val title = item.text("title_en") ?: item.text("title") ?: return@mapNotNull null
            if (adult(item, title)) return@mapNotNull null
            val poster = item["poster"]?.text("hq")?.let { "$mainUrl/image/poster/$it.webp" }
            val year = item["year"]?.asInt()?.takeIf { it > 0 }
            val type = if (item.text("type") == "movie") TvType.AnimeMovie else TvType.Anime
            newAnimeSearchResponse(title, "$mainUrl/$slug", type) {
                posterUrl = csPoster(poster)
                this.year = year
            }
        }.orEmpty().distinctBy { it.url }

    private fun adult(item: JsonNode, title: String): Boolean =
        title.contains("uncensored", true) || item.text("rating") == "Rx" ||
            item["genres"]?.any { it.asText().equals("Hentai", true) } == true || CsCategories.isAdultTitle(title)

    /** The players write addresses as "//host/…", "https:///host/…" or "https:////host/…". */
    private fun fixAddress(url: String): String {
        val u = url.trim()
        return when {
            u.startsWith("//") -> "https:$u"
            else -> u.replace(Regex("""^(https?):/{3,}"""), "$1://")
        }
    }

    private suspend fun api(path: String): JsonNode =
        mapper.readTree(app.get("$mainUrl/api/$path", headers = apiHeaders).text)

    private fun unescape(s: String) =
        s.replace("&quot;", "\"").replace("&#34;", "\"").replace("&amp;", "&").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")

    private fun JsonNode.text(field: String): String? =
        this[field]?.takeIf { !it.isNull && !it.isContainerNode }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val PLAYER_ORIGIN = "https://krussdomi.com"
    }
}
