package com.onepace

import com.csasian.shared.CsBackup
import com.csasian.shared.csPoster
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One Pace (onepace.net) re-edits One Piece arc by arc. Its watch page (/en/watch, ~5 MB of HTML) has it all:
 *  - each arc: <h2 id="{arc}-title"> with its name, covered chapters, episodes, length, a description and a
 *    backdrop picture just before it;
 *  - each episode: <h3><a href="#{arc}-{nn}">nn: TITLE</a></h3>, its chapters, length and description, then per
 *    version ("English Subtitles", "English Dub", "… with Closed Captions") its files by quality as
 *    /go/{arc}-{nn}?lang=…&type=…&res=… links (since 2026-12), each a redirect to pixeldrain.net/u/{id}. A file
 *    plays straight from pixeldrain.net/api/file/{id} (MP4, seekable).
 * The page is read once and kept for a while; it is read with plain text matching, not a document tree,
 * as it is large for a TV box.
 *
 * Title URLs are …/en/watch#{arc}; episode data is …/en/watch#{arc}-{nn}.
 */
class OnepaceProvider : MainAPI() {
    override var mainUrl = "https://onepace.net"
    override var name = "One Pace CS"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // The site's own heading for its list.
    override val mainPage = mainPageOf("arcs" to "Arcs")

    /** [link]: the site's /go/… address, a redirect to the file's pixeldrain page. */
    private class File(val version: String, val quality: String, val link: String)
    private class Ep(val slug: String, val number: Int?, val title: String, val about: String?, val minutes: Int?, val chapters: String?, val files: List<File>)
    private class Arc(val slug: String, val title: String, val about: String?, val chapters: String?, val picture: String?, val episodes: List<Ep>)

    private val lock = Mutex()
    private var arcs: List<Arc> = emptyList()
    private var readAt = 0L

    private suspend fun arcs(): List<Arc> = lock.withLock {
        if (arcs.isNotEmpty() && System.currentTimeMillis() - readAt < KEEP_MS) return@withLock arcs
        val html = app.get("$mainUrl/en/watch", headers = mapOf("User-Agent" to userAgent), timeout = 30L).body.string() // ~5 MB: NiceHttp's .text refuses that much
        arcs = parse(html).filter { it.episodes.isNotEmpty() }
        readAt = System.currentTimeMillis()
        arcs
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = if (page > 1) emptyList() else arcs().map { card(it) }
        return newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = true), false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // An arc by its name; "one pace" / "one piece" give every arc.
    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val all = arcs()
        val everything = listOf("one pace", "onepace", "one piece", "海贼王", "航海王", "ワンピース").any { q in it || it in q }
        return (if (everything) all else all.filter { q in it.title.lowercase() }).map { card(it) }
    }

    override suspend fun load(url: String): LoadResponse {
        val slug = url.substringAfter('#', "").ifBlank { throw ErrorLoadingException("Not an arc") }
        val arc = arcs().firstOrNull { it.slug == slug } ?: throw ErrorLoadingException("Arc not found")
        val episodes = arc.episodes.map { e ->
            newEpisode("$mainUrl/en/watch#${e.slug}") {
                name = e.title
                episode = e.number
                description = listOfNotNull(e.about, e.chapters?.let { "Chapters $it" }).joinToString("\n\n").ifBlank { null }
                runTime = e.minutes
            }
        }
        return newTvSeriesLoadResponse("One Pace: ${arc.title}", url, TvType.Anime, episodes) {
            posterUrl = csPoster(arc.picture)
            backgroundPosterUrl = csPoster(arc.picture)
            plot = listOfNotNull(arc.about, arc.chapters?.let { "Manga chapters $it" }).joinToString("\n\n").ifBlank { null }
            tags = listOf("One Piece", "Anime")
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        val slug = data.substringAfter('#', "")
        val ep = arcs().asSequence().flatMap { it.episodes }.firstOrNull { it.slug == slug } ?: return@loadLinks false
        // English subtitles first, then the dubs; higher quality first within each.
        val ordered = ep.files.sortedWith(compareBy({ versionRank(it.version) }, { -(it.quality.removeSuffix("p").toIntOrNull() ?: 0) }))
        // Each /go/ link answers with a redirect to the file's pixeldrain page; asked all at once.
        val ids = ordered.amap { f -> f to pixeldrainId(f.link) }
        var any = false
        for ((f, id) in ids) {
            if (id == null) continue
            any = true
            callback(
                newExtractorLink(name, "$name ${f.version} ${f.quality}", "https://pixeldrain.net/api/file/$id", ExtractorLinkType.VIDEO) {
                    quality = f.quality.removeSuffix("p").toIntOrNull() ?: 0
                    headers = mapOf("User-Agent" to userAgent)
                },
            )
        }
        any
    }

    /** The pixeldrain file a /go/ link leads to (pixeldrain.net/u/{id}), from its redirect. */
    private suspend fun pixeldrainId(link: String): String? = try {
        val res = app.get(mainUrl + link, headers = mapOf("User-Agent" to userAgent), allowRedirects = false, timeout = 20L)
        val to = res.headers["location"] ?: res.headers["Location"] ?: res.url
        PIXELDRAIN.find(to)?.groupValues?.get(1)
    } catch (_: Throwable) {
        null
    }

    private fun versionRank(v: String) = when {
        v.equals("English Subtitles", true) -> 0
        v.equals("English Dub", true) -> 1
        else -> 2
    }

    private fun card(a: Arc): SearchResponse =
        newAnimeSearchResponse("One Pace: ${a.title}", "$mainUrl/en/watch#${a.slug}", TvType.Anime) { posterUrl = csPoster(a.picture) }

    // ---------------------------------------------------------------- reading the page

    private fun parse(html: String): List<Arc> {
        val heads = ARC_HEAD.findAll(html).toList()
        return heads.mapIndexedNotNull { i, h ->
            val slug = h.groupValues[1]
            val start = h.range.first
            val end = heads.getOrNull(i + 1)?.range?.first ?: html.length
            val section = html.substring(start, end)
            val title = text(h.groupValues[2]).ifBlank { return@mapIndexedNotNull null }
            val firstEp = section.indexOf("<h3").let { if (it < 0) section.length else it }
            val intro = section.substring(0, firstEp)
            val picture = IMG.findAll(html.substring(maxOf(0, start - 6000), start)).lastOrNull()?.groupValues?.get(1)
                ?.replace("&amp;", "&")?.let { if (it.startsWith("/")) mainUrl + it.replace(Regex("""w=\d+"""), "w=640") else it }
            val episodes = EP_HEAD.findAll(section).toList().let { eps ->
                eps.mapIndexedNotNull { j, e ->
                    val block = section.substring(e.range.first, eps.getOrNull(j + 1)?.range?.first ?: section.length)
                    val epSlug = e.groupValues[1]
                    val head = text(e.groupValues[2])
                    val number = Regex("""-(\d+)$""").find(epSlug)?.groupValues?.get(1)?.toIntOrNull()
                    val files = files(block)
                    if (files.isEmpty()) return@mapIndexedNotNull null // not out yet
                    Ep(
                        epSlug, number,
                        head.replace(Regex("""^\d+\s*:?\s*"""), "").trim().ifBlank { "Episode ${number ?: j + 1}" },
                        PARA.find(block)?.groupValues?.get(1)?.let(::text)?.ifBlank { null },
                        fact(block, "Duration")?.let(::minutes),
                        fact(block, "Covered manga chapters"),
                        files,
                    )
                }
            }
            Arc(slug, title, PARA.find(intro)?.groupValues?.get(1)?.let(::text)?.ifBlank { null }, fact(intro, "Covered manga chapters"), picture, episodes)
        }
    }

    /** The files of an episode block: each version's name, then its pixeldrain files by quality. */
    private fun files(block: String): List<File> {
        val out = ArrayList<File>()
        var version: String? = null
        for (m in FILE_TOKEN.findAll(block)) {
            if (m.groupValues[1].isNotEmpty()) { version = text(m.groupValues[1]); continue }
            val v = version ?: continue
            val quality = text(m.groupValues[3])
            // Only the files by quality ("Pixeldrain" alone is another link of the page).
            if (Regex("""\d{3,4}p""").matches(quality)) out += File(v, quality, m.groupValues[2].replace("&amp;", "&"))
        }
        return out.distinctBy { it.link }
    }

    private fun fact(block: String, label: String): String? =
        Regex("""<span class="sr-only">${Regex.escape(label)}</span><span class="inline-block"> </span>([^<]+)<""").find(block)?.groupValues?.get(1)?.trim()

    private fun minutes(s: String): Int? {
        val h = Regex("""(\d+)\s*hr""").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val m = Regex("""(\d+)\s*min""").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return (h * 60 + m).takeIf { it > 0 }
    }

    private fun text(s: String) = s.replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").replace("&#x27;", "'").replace("&#39;", "'")
        .replace("&quot;", "\"").replace("&nbsp;", " ").replace(Regex("""\s+"""), " ").trim()

    companion object {
        private const val KEEP_MS = 30 * 60 * 1000L
        private val ARC_HEAD = Regex("""<h2[^>]*id="([a-z0-9-]+)-title"[^>]*>(.*?)</h2>""", RegexOption.DOT_MATCHES_ALL)
        private val EP_HEAD = Regex("""<h3[^>]*>\s*<a href="#([a-z0-9-]+-\d+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        private val IMG = Regex("""<img[^>]+src="([^"]+)"""")
        private val PARA = Regex("""<p class="mt-2[^"]*"[^>]*>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
        // A version's name, or a file link (/go/{episode}?lang=…&type=…&res=…) with its quality.
        private val FILE_TOKEN = Regex(
            """<span class="font-semibold">([^<]+)</span><span class="text-gray-300">|href="(/go/[a-z0-9-]+\?[^"]+)"[^>]*>.*?decoration-secondary">([^<]+)</span>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val PIXELDRAIN = Regex("""pixeldrain\.(?:net|com)/(?:u|api/file)/([A-Za-z0-9]+)""")
    }
}
