package com.oploverz

import com.csasian.shared.CsMore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Oploverz Plus (oploverz.xin): Indonesian fansub anime and anime films.
 *
 * The catalogue comes from the site's own open API (backapi.oploverz.ac/api): `/series` (with `q` for search,
 * `genres=<slug>`, `hot=true`; `pageSize` sets the page size), `/episodes` (latest releases, newest first) and
 * `/series/<slug>/episodes` (a show's whole list). A playable episode's servers are in the SvelteKit data of its page
 * (`/series/<slug>/episode/<n>/__data.json`; a film's redirects to `/movie/<slug>/<id>`), packed in SvelteKit's
 * flat format (values referring to each other by index), unpacked by [unpack].
 *
 * Links: Google's Blogger player (CloudStream's own Blogger extractor) and the Filedon downloads, whose embed page
 * hands out a signed MP4 address on Cloudflare R2 (seekable, no headers); Filedon appears both as a player and as a
 * download. Left out: the Abyss player (encrypted video), Upbolt (Cloudflare check), VikingFile (captcha) and the
 * other download hosts (Acefile, FileQ, Linkbox, Akira, Buzz). For shows of up to 30 episodes, episodes with only those
 * hosts are marked "(hanya di situs)" when the show is opened.
 */
class OploverzProvider : MainAPI() {
    override var mainUrl = "https://oploverz.xin"
    override var name = "Oploverz"
    override var lang = "id"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val json = ObjectMapper()
    private val headers = mapOf("User-Agent" to UA, "Accept" to "application/json")

    /** The site's home sections (its own headings) and a few of its genres. */
    override val mainPage = mainPageOf(
        "latest" to "Rilis Terbaru",
        "series?hot=true" to "Sedang Trending",
        "series?" to "Tayangan Baru Ditambahkan",
        "series?genres=action" to "Action",
        "series?genres=romance" to "Romance",
        "series?genres=comedy" to "Comedy",
        "series?genres=isekai" to "Isekai",
        "series?genres=fantasy" to "Fantasy",
        "series?genres=donghua" to "Donghua",
    )

    private suspend fun api(path: String): JsonNode =
        json.readTree(app.get("$API$path", headers = headers).text)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (items, more) = if (request.data == "latest") {
            val root = api("/episodes?page=$page&pageSize=$PAGE")
            root.path("data").mapNotNull { card(it.path("series")) }.distinctBy { it.url } to hasMore(root)
        } else {
            val sep = if (request.data.endsWith("?")) "" else "&"
            val root = api("/${request.data}${sep}page=$page&pageSize=$PAGE")
            root.path("data").mapNotNull { card(it) } to hasMore(root)
        }
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, more))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val root = api("/series?q=${URLEncoder.encode(query.trim(), "UTF-8")}&page=$page&pageSize=$PAGE")
        return newSearchResponseList(root.path("data").mapNotNull { card(it) }, hasMore(root))
    }

    private fun hasMore(root: JsonNode): Boolean {
        val meta = root.path("meta")
        return meta.path("currentPage").asInt(0) < meta.path("lastPage").asInt(0)
    }

    private fun isMovie(series: JsonNode) = text(series, "releaseType").equals("Movie", ignoreCase = true)

    private fun card(series: JsonNode): SearchResponse? {
        val slug = text(series, "slug") ?: return null
        val title = text(series, "title") ?: return null
        val type = if (isMovie(series)) TvType.AnimeMovie else TvType.Anime
        return newAnimeSearchResponse(title, "$mainUrl/series/$slug", type) {
            posterUrl = text(series, "poster")
        }
    }

    override suspend fun load(url: String): LoadResponse {
        CsMore.load(this, url)?.let { return it }
        val slug = url.substringAfter("/series/").substringAfter("/movie/").substringBefore('?').substringBefore('/').trim()
        if (slug.isEmpty()) throw ErrorLoadingException("Anime tidak ditemukan")
        val series = api("/series/$slug").path("data")
        val title = text(series, "title") ?: throw ErrorLoadingException("Anime tidak ditemukan")
        val list = api("/series/$slug/episodes?page=1&pageSize=5000").path("data")
        val numbers = list.mapNotNull { ep -> text(ep, "episodeNumber")?.let { it to ep } }
        // Many current shows have their early episodes only on hosts the source can't play (Abyss, VikingFile):
        // for a short show, each episode is checked so those are marked instead of answering "no links".
        val siteOnly: Set<String> = if (numbers.size in 1..MAX_CHECKED) {
            coroutineScope {
                numbers.map { (n, _) -> async { n to runCatching { episodeData("/series/$slug/episode/$n")?.let { playable(it) } }.getOrNull() } }
                    .awaitAll().filter { it.second == false }.map { it.first }.toSet()
            }
        } else emptySet()
        val episodes = numbers.map { (number, ep) ->
            newEpisode("/series/$slug/episode/$number") {
                episode = number.toDoubleOrNull()?.toInt()
                val title = text(ep, "title") ?: "Episode $number"
                name = if (number in siteOnly) "$title ($SITE_ONLY)" else title
            }
        }.sortedBy { it.episode ?: 0 }
        val movie = isMovie(series)
        val tags = series.path("genres").mapNotNull { text(it, "name") }
        val poster = text(series, "poster")
        val plot = text(series, "description")
        val year = text(series, "releaseDate")?.take(4)?.toIntOrNull()
        val score = series.path("score").asDouble(0.0).takeIf { it > 0 }
        val link = "$mainUrl/series/$slug"
        if (movie && episodes.size == 1) {
            return newMovieLoadResponse(title, link, TvType.AnimeMovie, episodes.first().data) {
                posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
        }
        return newAnimeLoadResponse(title, link, if (movie) TvType.AnimeMovie else TvType.Anime) {
            posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            japName = text(series, "japaneseTitle")
            showStatus = when (text(series, "status")) { "Completed" -> ShowStatus.Completed; "Ongoing" -> ShowStatus.Ongoing; else -> null }
            score?.let { this.score = Score.from10(it) }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episode = episodeData(data) ?: return false
        var found = false
        val seen = HashSet<String>()
        episode.path("streamUrl").forEach { s ->
            val url = text(s, "url") ?: return@forEach
            if (url.contains("blogger.com/video")) {
                if (runCatching { loadExtractor(url, "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)) found = true
            } else if (url.contains("filedon.co/") && seen.add(filedonId(url))) {
                val file = runCatching { filedon(url) }.getOrNull() ?: return@forEach
                val label = text(s, "source").orEmpty()
                callback(newExtractorLink(name, "Filedon $label".trim(), file, ExtractorLinkType.VIDEO) {
                    this.quality = getQualityFromName(label)
                })
                found = true
            }
        }
        episode.path("downloadUrl").forEach { format ->
            format.path("resolutions").forEach { res ->
                val quality = text(res, "quality").orEmpty()
                res.path("download_links").forEach { dl ->
                    val host = text(dl, "host").orEmpty()
                    val url = text(dl, "url") ?: return@forEach
                    if (url.contains("filedon.co/") && seen.add(filedonId(url))) {
                        val file = runCatching { filedon(url) }.getOrNull() ?: return@forEach
                        callback(newExtractorLink(name, "Filedon $quality".trim(), file, ExtractorLinkType.VIDEO) {
                            this.quality = getQualityFromName(quality)
                        })
                        found = true
                    }
                }
            }
        }
        return found
    }

    /** Whether an episode has a server the source plays (Blogger, Filedon). */
    private fun playable(episode: JsonNode): Boolean {
        val urls = ArrayList<String>()
        episode.path("streamUrl").forEach { s -> text(s, "url")?.let { urls.add(it) } }
        episode.path("downloadUrl").forEach { f -> f.path("resolutions").forEach { r -> r.path("download_links").forEach { d -> text(d, "url")?.let { urls.add(it) } } } }
        return urls.any { it.contains("blogger.com/video") || it.contains("filedon.co/") }
    }

    /** The `episode` object of an episode page's SvelteKit data, following the page's redirect (films). */
    private suspend fun episodeData(path: String): JsonNode? {
        // newEpisode() runs fixUrl on its data: keep only the path.
        var target = if (path.startsWith("http")) "/" + path.substringAfter("://").substringAfter('/') else path
        var tries = 0
        while (tries < 3) {
            tries++
            val root = json.readTree(app.get("$mainUrl$target/__data.json", headers = headers).text)
            if (text(root, "type") == "redirect") {
                target = text(root, "location") ?: return null
                continue
            }
            root.path("nodes").forEach { node ->
                if (text(node, "type") != "data") return@forEach
                val data = node.path("data")
                val top = data.path(0)
                if (top.isObject && top.has("episode")) {
                    val ep = unpack(data, top.path("episode").asInt(-1), 0)
                    if (ep.isObject) return ep
                }
            }
            return null
        }
        return null
    }

    /** Unpacks SvelteKit's flat data: objects and arrays hold the indexes of their values. */
    private fun unpack(arr: JsonNode, index: Int, depth: Int): JsonNode {
        val f = JsonNodeFactory.instance
        if (index < 0 || index >= arr.size() || depth > 30) return f.nullNode()
        val v = arr.path(index)
        if (v.isObject) {
            val o = f.objectNode()
            val names = v.fieldNames()
            while (names.hasNext()) {
                val k = names.next()
                val ref = v.path(k)
                o.set<JsonNode>(k, if (ref.isInt) unpack(arr, ref.asInt(), depth + 1) else f.nullNode())
            }
            return o
        }
        if (v.isArray) {
            if (v.size() > 0 && v.path(0).isTextual && v.path(0).asText() in setOf("Date", "Set", "Map")) return v.path(1)
            val a = f.arrayNode()
            var i = 0
            while (i < v.size()) {
                val ref = v.path(i)
                a.add(if (ref.isInt) unpack(arr, ref.asInt(), depth + 1) else f.nullNode())
                i++
            }
            return a
        }
        return v
    }

    private fun filedonId(url: String) = url.substringAfter("/view/").substringAfter("/embed/").substringBefore('?').substringBefore('/').trim()

    /** The signed MP4 address that a Filedon file's embed page hands out. */
    private suspend fun filedon(url: String): String? {
        val id = filedonId(url)
        if (id.isEmpty()) return null
        val html = app.get("https://filedon.co/embed/$id", headers = mapOf("User-Agent" to UA)).text
            .replace("\\/", "/").replace("&quot;", "\"").replace("&amp;", "&")
        return Regex("""https://[0-9a-f]+\.r2\.cloudflarestorage\.com/[^"'\s<>\\]+""").find(html)?.value
    }

    private fun text(node: JsonNode, key: String): String? =
        node.path(key).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private companion object {
        const val API = "https://backapi.oploverz.ac/api"
        const val PAGE = 30
        const val MAX_CHECKED = 30
        const val SITE_ONLY = "hanya di situs"
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
