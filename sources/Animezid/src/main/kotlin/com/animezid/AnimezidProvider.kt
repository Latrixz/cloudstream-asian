package com.animezid

import com.csasian.shared.csPoster
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * أنمي زد (animezid.org), an Arabic PHP site (template "az-modern"):
 *  - lists:   /category.php?cat=<slug>  60 cards a page; series lists page with &series_page=N, video lists with &page=N
 *  - search:  /search.php?keywords=<q>
 *  - series:  /series/<slug>/  seasons in .az-series-seasons-grid -> /series/<slug>/season/<n>/ (every episode of it in
 *    .az-series-episode-grid-item, data-episode-number / data-episode-title)
 *  - video:   /watch.php?vid=<id>  (a film, or an episode whose breadcrumb names its series)
 *  - player:  /play.php?vid=<id>
 * The catalogue pages are plain HTML. The player page asks the site for its servers with a proof its own script works
 * out in the browser, and each server opens in a frame through a one-time launch address that only a real browser
 * frame may open. So playback runs the site's own page in the app's built-in browser: the script below presses each
 * free watch server in turn, exactly as a person would, and the app reports where each frame lands (the host's embed
 * page). Download links and the site's own player are members' features and are left alone; Abyss (encrypted),
 * MegaMax and DoodStream are skipped. Nothing about the browser is disguised.
 */
class AnimezidProvider : MainAPI() {
    override var mainUrl = "https://animezid.org"
    override var name = "أنمي زد AnimeZid"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.Cartoon, TvType.AnimeMovie, TvType.Movie)

    override val mainPage = mainPageOf(
        "new-eps" to "حلقات جديدة",
        "new-anime-eps" to "أحدث حلقات الأنمي",
        "new-series-eps" to "احدث حلقات الكرتون",
        "new-movies" to "أحدث الافلام المضافة",
        "anime" to "الأنمي",
        "dubbed-anime" to "مسلسلات انمي مدبلجة",
        "spacetoon" to "سبيستون",
        "cartoon" to "مسلسلات كرتون",
        "disney-masr" to "ديزني بالمصري",
        "disney-arabic" to "ديزني بالعربية الفصحى",
        "disney-series" to "مسلسلات ديزني",
        "dubbed-animation" to "أفلام انيميشن مدبلجة",
        "subbed-animation" to "أفلام انيميشن مترجمة",
        "translated-anime" to "مسلسلات انيميشن مترجمة",
        "movies" to "الأفلام",
        "dubbed-movies" to "أفلام لايف اكشن مدبلجة",
        "english-movies" to "أفلام أجنبية",
        "series" to "المسلسلات",
    )

    private val seriesLists = setOf("anime", "dubbed-anime", "spacetoon", "cartoon", "series")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val param = if (request.data in seriesLists) "series_page" else "page"
        val url = "$mainUrl/category.php?cat=${request.data}" + if (page > 1) "&$param=$page" else ""
        val document = app.get(url, referer = "$mainUrl/").document
        val items = cards(document)
        val hasNext = document.select("a[href*=$param=${page + 1}]").isNotEmpty()
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        return cards(app.get("$mainUrl/search.php?keywords=$q", referer = "$mainUrl/").document)
    }

    private fun cards(document: Document): List<SearchResponse> =
        document.select("a.az-card__link").mapNotNull { toCard(it) }.distinctBy { it.url }

    private fun toCard(a: Element): SearchResponse? {
        val href = a.attr("abs:href").ifBlank { return null }
        val isSeries = href.contains("/series/")
        if (!isSeries && !href.contains("watch.php?vid=")) return null
        if (href.contains("/season/")) return null
        val title = a.selectFirst(".az-card__title")?.text()?.trim()?.ifBlank { null }
            ?: a.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null } ?: return null
        val poster = a.selectFirst("img")?.attr("abs:src")
        val dubbed = a.selectFirst(".az-badge--quality")?.text()?.contains("مدبلج") == true || title.contains("مدبلج")
        return if (isSeries) {
            newAnimeSearchResponse(title, href, TvType.Anime) {
                posterUrl = csPoster(poster)
                addDubStatus(dubbed)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { posterUrl = csPoster(poster) }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        if (url.contains("watch.php")) {
            val document = app.get(url, referer = "$mainUrl/").document
            // An episode page names its series in the breadcrumb: open the whole series instead.
            val series = document.select("nav.az-cinema-breadcrumb a[href*=/series/], nav.az-breadcrumb a[href*=/series/]")
                .firstOrNull()?.attr("abs:href")
            if (series != null) return loadSeries(series.substringBefore("/season/").let { if (it.endsWith("/")) it else "$it/" })
            return loadVideo(url, document)
        }
        return loadSeries(url)
    }

    private fun cleanTitle(raw: String?): String? =
        raw?.substringBefore(" | أنمي زد")?.substringBefore(" - جميع المواسم")?.trim()?.ifBlank { null }

    private fun description(document: Document): String? =
        (document.selectFirst(".az-cinema-summary, .az-series-description p, .az-series-descr p")?.text()
            ?: document.selectFirst("meta[name=description]")?.attr("content"))?.trim()?.ifBlank { null }

    private fun year(document: Document): Int? =
        document.select(".az-cinema-meta__copy, .az-card__meta span, .az-series-meta span").firstNotNullOfOrNull {
            Regex("""\b(19|20)\d{2}\b""").find(it.text())?.value?.toIntOrNull()
        }

    private suspend fun loadVideo(url: String, document: Document): LoadResponse? {
        val title = cleanTitle(document.selectFirst("h1")?.text()) ?: cleanTitle(document.selectFirst("meta[property=og:title]")?.attr("content")) ?: return null
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
        val vid = url.substringAfter("vid=").substringBefore('&')
        val tags = document.select(".az-cinema-meta__copy").firstOrNull { it.selectFirst("small")?.text() == "النوع" }
            ?.selectFirst("button, a")?.text()?.split('،', ',')?.map { it.trim() }?.filter { it.isNotBlank() }
        return newMovieLoadResponse(title, url, TvType.Movie, "$mainUrl/play.php?vid=$vid") {
            posterUrl = csPoster(poster)
            plot = description(document)
            year = year(document)
            this.tags = tags
        }
    }

    private suspend fun loadSeries(url: String): LoadResponse? {
        val document = app.get(url, referer = "$mainUrl/").document
        val title = cleanTitle(document.selectFirst("meta[property=og:title]")?.attr("content"))
            ?: cleanTitle(document.selectFirst("h1")?.text()) ?: return null
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
        val seasonLinks = document.select(".az-series-seasons-grid a.az-card__link").map { it.attr("abs:href") }.distinct()
        val pages: List<Pair<Int?, Document>> = if (seasonLinks.isEmpty()) listOf(null to document) else
            seasonLinks.amap { link ->
                val n = Regex("""/season/(\d+)""").find(link)?.groupValues?.get(1)?.toIntOrNull()
                n to (runCatching { app.get(link, referer = url).document }.getOrNull() ?: return@amap null)
            }.filterNotNull().sortedBy { it.first ?: 0 }
        val episodes = pages.flatMap { (season, page) -> episodesOf(page, season) }.distinctBy { it.data }
        val dubbed = title.contains("مدبلج")
        return newAnimeLoadResponse(title, url, TvType.Anime) {
            posterUrl = csPoster(poster)
            plot = description(document)
            year = year(document)
            addEpisodes(if (dubbed) DubStatus.Dubbed else DubStatus.Subbed, episodes)
        }
    }

    private fun episodesOf(page: Document, season: Int?): List<Episode> {
        val items = page.select(".az-series-episode-grid-item")
        if (items.isNotEmpty()) return items.mapNotNull { item ->
            val a = item.selectFirst("a[href*=watch.php?vid=]") ?: return@mapNotNull null
            val vid = a.attr("href").substringAfter("vid=").substringBefore('&')
            newEpisode("$mainUrl/play.php?vid=$vid") {
                name = item.attr("data-episode-title").ifBlank { null } ?: a.selectFirst(".az-card__title")?.text()
                episode = item.attr("data-episode-number").toIntOrNull()
                this.season = season
                posterUrl = csPoster(a.selectFirst("img")?.attr("abs:src"))
            }
        }
        return page.select("a.az-card__link[href*=watch.php?vid=]").mapNotNull { a ->
            val vid = a.attr("href").substringAfter("vid=").substringBefore('&')
            val label = a.selectFirst(".az-card__title")?.text()
            newEpisode("$mainUrl/play.php?vid=$vid") {
                name = label
                episode = label?.let { Regex("""الحلقة\s*(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                this.season = season
            }
        }.sortedBy { it.episode ?: 0 }
    }

    // ---------------------------------------------------------------- playback

    @Volatile private var lastScript: String? = null

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val vid = data.substringAfter("vid=").substringBefore('&').substringAfterLast('/')
        val playUrl = "$mainUrl/play.php?vid=$vid"
        val tag = "v" + (1..8).map { "abcdefghijklmnopqrstuvwxyz0123456789"[(Math.random() * 36).toInt()] }.joinToString("")
        val found = LinkedHashSet<String>()
        var outcome: String? = null
        var firstLinkAt = 0L
        var any = false
        val emit: (ExtractorLink) -> Unit = { link ->
            synchronized(found) { any = true; if (firstLinkAt == 0L) firstLinkAt = System.currentTimeMillis() }
            callback(link)
        }
        val resolver = WebViewResolver(
            interceptUrl = Regex("""^never-matches$"""),
            additionalUrls = listOf(Regex(Regex.escape(SINK_HOST))) + HOSTS,
            script = script(tag),
            scriptCallback = { r -> lastScript = r },
            timeout = 45_000L,
        )
        val began = System.currentTimeMillis()
        var failure: Throwable? = null
        coroutineScope {
            val scope = this
            failure = runCatching {
                resolver.resolveUsingWebView(playUrl, "$mainUrl/watch.php?vid=$vid", emptyMap(), "GET") { request ->
                    val url = request.url
                    val address = url.toString()
                    if (url.host == SINK_HOST) {
                        val step = url.pathSegments.getOrNull(1)
                        if (url.pathSegments.firstOrNull() == tag && step != null && step != "tick") outcome = step
                    } else if (HOSTS.any { it.containsMatchIn(address) } && !address.contains(".m3u8")) {
                        // Read each server page as soon as its frame lands there, while the next server is pressed.
                        val fresh = synchronized(found) { found.add(address) }
                        if (fresh) scope.launch(Dispatchers.IO) {
                            runCatching {
                                if (address.contains("uqload")) uqload(address, emit)
                                else loadExtractor(address, "$mainUrl/", subtitleCallback, emit)
                            }
                        }
                    } else if (address.contains(".m3u8")) {
                        synchronized(found) { found.add(address) }
                    }
                    // Done when the page has pressed every server, or a few seconds after the first playable link
                    // (Uqload is pressed first), so the player doesn't wait for every server.
                    val first = synchronized(found) { firstLinkAt }
                    outcome != null || (first > 0 && System.currentTimeMillis() - first > EXTRA_MS)
                }
            }.exceptionOrNull()
        }
        val urls = synchronized(found) { found.toList() }
        android.util.Log.i("Animezid", "$vid: ${urls.size} server pages in ${System.currentTimeMillis() - began} ms " +
            "(first link after ${if (firstLinkAt > 0) firstLinkAt - began else -1} ms), outcome $outcome, " +
            "script said ${lastScript?.take(60)}: ${urls.joinToString { it.substringBefore('?').take(80) }}")
        if (urls.isEmpty()) {
            android.util.Log.w("Animezid", "Animezid Error-check: $vid: no server page; outcome $outcome, " +
                "failure ${failure?.let { it.javaClass.name + ": " + it.message?.take(200) }}")
            if (outcome == "app") throw ErrorLoadingException("هذه الحلقة متاحة في تطبيق أنمي زد فقط")
            if (outcome == "none") throw ErrorLoadingException("لا توجد سيرفرات مشاهدة مجانية لهذه الحلقة")
            throw ErrorLoadingException("لم تفتح صفحة أنمي زد في المتصفح المدمج، حاول مرة أخرى")
        }
        // Stream addresses the app saw a player ask for, only when no server page gave a link.
        if (!any) urls.filter { it.contains(".m3u8") }.forEach { m3u8 ->
            val host = m3u8.substringAfter("://").substringBefore('/').split('.').takeLast(2).joinToString(".")
            emit(newExtractorLink(name, "$name ${hostLabel(m3u8)}", m3u8, ExtractorLinkType.M3U8) {
                referer = "https://$host/"
                quality = Qualities.Unknown.value
            })
        }
        if (!any) android.util.Log.w("Animezid", "Animezid Error-check: $vid: server pages gave no link: " +
            urls.joinToString { it.substringBefore('?').take(80) })
        return any
    }

    private fun hostLabel(url: String): String = when {
        url.contains("uqload") -> "Uqload"
        url.contains("vidtube") -> "VidTube"
        url.contains("rubyvid") || url.contains("streamruby") -> "StreamRuby"
        url.contains("todayfiles") -> "TodayFiles"
        else -> url.substringAfter("://").substringBefore('/')
    }

    /** Uqload's embed page packs its player setup (p,a,c,k,e,d); the HLS address is inside. */
    private suspend fun uqload(embed: String, callback: (ExtractorLink) -> Unit) {
        val origin = embed.substringBefore("/embed").substringBefore("/e/").let { if (it.startsWith("http")) it else "https://uqload.vc" }
        val html = app.get(embed, referer = "$mainUrl/").text
        val script = runCatching { getAndUnpack(html) }.getOrDefault("").replace("\\/", "/")
        val m3u8 = Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""").find(script + html)?.value
        if (m3u8 != null) {
            callback(newExtractorLink(name, "$name Uqload", m3u8, ExtractorLinkType.M3U8) {
                referer = "$origin/"
                quality = Qualities.Unknown.value
            })
            return
        }
        Regex("""https?://[^"'\s]+\.mp4[^"'\s]*""").find(script + html)?.value?.let { mp4 ->
            callback(newExtractorLink(name, "$name Uqload", mp4, ExtractorLinkType.VIDEO) {
                referer = "$origin/"
                quality = Qualities.Unknown.value
            })
        }
    }

    /**
     * Runs in the site's play page (the app may run it again every ~0.7 s; it starts only once). It waits for the
     * page's own server list, presses each free watch server in turn as a person would, then tells the app it is
     * done by asking for an address on a reserved `.invalid` host that never leaves the device.
     */
    private fun script(tag: String): String = """
(function(){
 if(window.__az_$tag) return window.__az_$tag;
 window.__az_$tag='waiting';
 var skip=/abyss|megamax|dood/i, start=Date.now();
 function ping(){var u='https://$SINK_HOST/$tag/tick/'+Date.now();try{fetch(u,{mode:'no-cors'}).catch(function(){})}catch(e){}}
 function tell(what){window.__az_$tag=what;var u='https://$SINK_HOST/$tag/'+what;try{new Image().src=u}catch(e){}try{fetch(u,{mode:'no-cors'}).catch(function(){})}catch(e){}}
 var timer=setInterval(function(){
  if(document.querySelector('.az-app-only-lock')){clearInterval(timer);tell('app');return}
  var all=[].slice.call(document.querySelectorAll('button.az-server-button[data-source-type="embedded_web"]'));
  if(!all.length){if(Date.now()-start>20000){clearInterval(timer);tell('none')}return}
  clearInterval(timer);
  var rank=function(b){var t=(b.textContent||'').toLowerCase();return /uqload/.test(t)?0:/vidtube/.test(t)?1:/ruby/.test(t)?2:3};
  var list=all.filter(function(b){return !skip.test(b.textContent||'')}).sort(function(a,b){return rank(a)-rank(b)});
  if(!list.length){tell('none');return}
  var i=0;window.__az_$tag='pressing';
  (function next(){if(i>=list.length){setTimeout(function(){tell('done')},1500);return}
   try{list[i].click()}catch(e){}i++;ping();setTimeout(ping,900);setTimeout(next,1800)})();
 },400);
 return 'started';
})();
""".trimIndent()

    companion object {
        const val SINK_HOST = "animezid-answer.invalid"
        /** How long other servers may still come in after the first playable link. */
        const val EXTRA_MS = 3_000L
        /** Where the free watch servers' frames land, and the stream addresses their players ask for. */
        val HOSTS = listOf(
            Regex("""^https?://(?:[a-z0-9-]+\.)*uqload\.[a-z]+/embed-[^/]+\.html"""),
            Regex("""^https?://[a-z0-9-]+\.uqload\.[a-z]+/hls[^?]*\.m3u8"""),
            Regex("""^https?://(?:[a-z0-9-]+\.)*vidtube\.[a-z]+/(?:e|embed)/"""),
            Regex("""^https?://(?:[a-z0-9-]+\.)*(?:rubyvidhub|streamruby)\.[a-z]+/(?:e|embed)/"""),
            Regex("""^https?://(?:[a-z0-9-]+\.)*todayfiles-play\.[a-z]+/(?![^?#]*\.(?:js|css|png|jpe?g|svg|woff2?|ttf|ico|webp|gif|json|map)(?:[?#]|$))[^?#]+"""),
        )
    }
}
