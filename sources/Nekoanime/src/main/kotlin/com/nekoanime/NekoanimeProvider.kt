package com.nekoanime

import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MultipartBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * NekoAnime (nekoanime.mx), Spanish-subtitled anime:
 *  - home:    "Episodios recientes" (article.episode) and "Últimos Anime" (article.item)
 *  - search:  /search/<q>/<page>/      genre: /genre/<slug>/<page>/   (div.result-item cards)
 *  - series:  /<slug>/  episodes inline as `var li = [[id, number, hash], ...]`
 *  - episode: /<slug>/<number>/  carries a one-time code in <meta property="nekocode">. The page's own player
 *    posts it back to the same address (FirstGet, InfoApi, nekocode) for its server list and a fresh code, then
 *    posts (srvid, src, nekocode) per server for its video address on the site, which forwards to open HLS on
 *    cloud1.nekoanime.mx. The same two posts are made here.
 */
class NekoanimeProvider : MainAPI() {
    override var mainUrl = "https://nekoanime.mx"
    override var name = "NekoAnime"
    override var lang = "es"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val json = ObjectMapper()

    override val mainPage = mainPageOf(
        "recent" to "Episodios recientes",
        "latest" to "Últimos Anime",
        "genre/accion" to "Acción",
        "genre/aventura" to "Aventura",
        "genre/comedia" to "Comedia",
        "genre/drama" to "Drama",
        "genre/fantasia" to "Fantasía",
        "genre/isekai" to "Isekai",
        "genre/romance" to "Romance",
        "genre/shounen" to "Shounen",
        "genre/seinen" to "Seinen",
        "genre/sobrenatural" to "Sobrenatural",
        "genre/slice-of-life" to "Recuentos de la Vida",
        "genre/misterio" to "Misterio",
        "genre/sci-fi" to "Sci-Fi",
        "genre/Deportes" to "Deportes",
        "genre/reencarnacion" to "Reencarnación",
        "genre/terror" to "Horror",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "recent" || request.data == "latest") {
            if (page > 1) return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
            val document = app.get("$mainUrl/").document
            val items = if (request.data == "recent") {
                document.select("#dt-episodes article.episode a").mapNotNull { a ->
                    val href = fixUrl(a.attr("href").ifBlank { return@mapNotNull null })
                    val series = a.selectFirst(".serie")?.text()?.trim()?.ifBlank { null } ?: return@mapNotNull null
                    val number = a.selectFirst(".number")?.text()?.trim()
                    newAnimeSearchResponse(listOfNotNull(series, number).joinToString(" · "), href, TvType.Anime) {
                        posterUrl = csPoster(a.selectFirst("img")?.attr("src")?.let { fixUrl(it) })
                    }
                }
            } else cards(document.select("#dt-animes article.item"))
            return newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = request.data == "recent"), hasNext = false)
        }
        val document = app.get("$mainUrl/${request.data}/" + if (page > 1) "$page/" else "").document
        val items = cards(document.select("div.result-item"))
        val hasNext = document.select("a[href$=/${request.data}/${page + 1}/]").isNotEmpty()
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        return cards(app.get("$mainUrl/search/$q/").document.select("div.result-item"))
    }

    private fun cards(elements: List<Element>): List<SearchResponse> = elements.mapNotNull { el ->
        val a = el.selectFirst("a[href]") ?: return@mapNotNull null
        val href = fixUrl(a.attr("href").ifBlank { return@mapNotNull null })
        val img = el.selectFirst("img")
        val title = el.selectFirst(".title a, h3.serie")?.text()?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null } ?: return@mapNotNull null
        val movie = el.text().contains("Película")
        newAnimeSearchResponse(title, href, if (movie) TvType.AnimeMovie else TvType.Anime) {
            posterUrl = csPoster(img?.attr("src")?.let { fixUrl(it) })
            year = el.selectFirst(".year")?.text()?.trim()?.toIntOrNull()
        }
    }.distinctBy { it.url }

    private fun slugOf(url: String): String = url.removePrefix(mainUrl).trim('/').substringBefore('/')

    override suspend fun load(url: String): LoadResponse? {
        val slug = slugOf(url).ifBlank { return null }
        val seriesUrl = "$mainUrl/$slug/"
        val document = app.get(seriesUrl).document
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null }
            ?: document.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = document.selectFirst(".anim-img img")?.attr("src")?.let { fixUrl(it) }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = document.selectFirst(".synp_cont p, .synp_cont .synopsis")?.text()?.trim()?.ifBlank { null }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.let { org.jsoup.Jsoup.parse(it).text() }
        val tags = document.select(".cont-genres a.lnk-genre").map { it.text().trim() }.filter { it.isNotBlank() }
        val airing = document.selectFirst(".ani-status")?.text()?.contains("emisión", true) == true
        val year = document.select(".status_cont .info").firstOrNull { it.text().contains("Emitido") }
            ?.text()?.let { Regex("""\b(19|20)\d{2}\b""").find(it)?.value?.toIntOrNull() }
        val episodes = episodeList(document).map { (number, hash) ->
            newEpisode("$mainUrl/$slug/$number/") {
                name = "Episodio $number"
                episode = number.toIntOrNull()
                posterUrl = "https://cdn.nekoanime.mx/assets/images/videos/neko_$hash.webp"
            }
        }
        val movie = document.text().contains("Película") && episodes.size <= 1
        return newAnimeLoadResponse(title, seriesUrl, if (movie) TvType.AnimeMovie else TvType.Anime) {
            posterUrl = csPoster(poster)
            this.plot = plot
            this.tags = tags
            this.year = year
            showStatus = if (airing) ShowStatus.Ongoing else ShowStatus.Completed
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    /** The page's `var li = [[id, number, hash], ...]`, as (number, hash), oldest first. */
    private fun episodeList(document: Document): List<Pair<String, String>> {
        val script = document.select("script").map { it.data() }.firstOrNull { it.contains("var li") } ?: return emptyList()
        val raw = Regex("""var\s+li\s*=\s*(\[.*?\]\s*\])\s*;""", RegexOption.DOT_MATCHES_ALL).find(script)?.groupValues?.get(1)
            ?: return emptyList()
        val node = runCatching { json.readTree(raw) }.getOrNull() ?: return emptyList()
        return node.mapNotNull { row ->
            val number = row.get(1)?.asText()?.ifBlank { null } ?: return@mapNotNull null
            number to (row.get(2)?.asText() ?: "")
        }.sortedBy { it.first.toDoubleOrNull() ?: 0.0 }
    }

    private fun form(vararg pairs: Pair<String, String>): MultipartBody {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
        pairs.forEach { (k, v) -> body.addFormDataPart(k, v) }
        return body.build()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeUrl = data
        val page = app.get(episodeUrl)
        val code = page.document.selectFirst("meta[property=nekocode]")?.attr("content")?.ifBlank { null }
            ?: throw ErrorLoadingException("NekoAnime no dio el código del episodio")
        val headers = mapOf("Referer" to episodeUrl, "Origin" to mainUrl)
        // The code belongs to the page's session: the posts carry the session cookie the page set.
        val cookies = page.cookies
        val info = app.post(episodeUrl, headers = headers, cookies = cookies, requestBody = form(
            "FirstGet" to "true", "InfoApi" to "true", "nekocode" to code,
        )).text.let { json.readTree(it) }
        val key = info.get("randomApiKey")?.asText()?.ifBlank { null } ?: code
        val servers = info.get("servers")?.asText()?.let { runCatching { json.readTree(it) }.getOrNull() }?.toList().orEmpty()
        if (servers.isEmpty()) android.util.Log.w("Nekoanime", "Nekoanime Error-check: no servers for $episodeUrl")
        var found = false
        servers.forEach { server ->
            val src = server.get(0)?.asText() ?: return@forEach
            val label = server.get(1)?.asText().orEmpty()
            val id = server.get(2)?.asText() ?: return@forEach
            runCatching {
                val r = json.readTree(app.post(episodeUrl, headers = headers, cookies = cookies, requestBody = form(
                    "srvid" to id, "src" to src, "nekocode" to key,
                )).text)
                if (r.get("local")?.asBoolean() != true) return@runCatching
                val s = r.get("slash")?.asText() ?: "/"
                val url = listOf("server", "type", "id", "numbercod", "session")
                    .joinToString(s) { r.get(it)?.asText().orEmpty() } + s
                val hls = r.get("hls")?.asBoolean() == true
                // The site's address only answers its own session and forwards to the file server (whose
                // addresses are open), so it is followed here, with the session, and the player gets the target.
                val target = app.get(url, headers = headers, cookies = cookies, allowRedirects = false)
                    .headers["Location"]?.let { fixUrl(it) }
                val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                callback(newExtractorLink(name, "$name $src ${label}".trim(), target ?: url,
                    if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    referer = "$mainUrl/"
                    quality = Qualities.Unknown.value
                    if (target == null && cookieHeader.isNotBlank()) this.headers = mapOf("Cookie" to cookieHeader)
                })
                found = true
            }
        }
        return found
    }
}
