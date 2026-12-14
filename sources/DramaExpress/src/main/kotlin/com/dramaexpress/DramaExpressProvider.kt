package com.dramaexpress

import com.csasian.shared.CsBackup
import com.csasian.shared.CsBase64
import com.csasian.shared.CsBrowse
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DramaExpress (dramaexpress.net): English short dramas from 100+ short-drama apps. Cloudflare turns away curl but
 * lets an app's HTTP client through. Pages are server-rendered (Next.js):
 *  - lists: /category/{slug}[/page/{n}] (its genres, and New Releases, Most Watched, Trending Now),
 *    /source/{app}[/page/{n}] (one app's titles), /search?q=; 24 cards a page, each
 *    <a aria-label="{title}" href="/series/{slug}"><img … src="{poster}">;
 *  - a series: /series/{slug}: og:title "… - Watch All {n} Episodes Free | DramaExpress", og:description,
 *    og:image, and its id in the page's data ("bookId":"…"); its episodes are numbered 1..n.
 *  - an episode: /api/episode-source/{bookId}/{n}?lang=en&refresh=1 (with the site as referer) →
 *    {descriptor:{chain:[{enc, type mp4|hls, source, encByQuality:{720:…,1080:…}}], subtitle:{enc, language}}}.
 *    Each enc is AES-GCM (a 12-byte nonce, then the text) with the key in the site's own player; refresh=1 asks
 *    for a fresh address (each lasts about 20 minutes). DramaBox's own .encrypt.mp4 files are scrambled; our small
 *    server on the device unscrambles them (DramaBoxMp4), as it does ShortTV's scrambled HLS (ShortTvRelay).
 *
 * Title URLs are {mainUrl}/series/{slug}; episode data is {mainUrl}/episode/{bookId}/{n}.
 */
class DramaExpressProvider : MainAPI() {
    override var mainUrl = "https://dramaexpress.net"
    override var name = "DramaExpress Shorts"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.AsianDrama)

    private val mapper = ObjectMapper()
    private val headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")

    /** Category browsing (shared/CsBrowse.kt): the site's genres, then its biggest apps. */
    private val browse = CsBrowse(
        this, name,
        CATEGORIES.map { (slug, label) -> CsBrowse.Section("category/$slug", label, english = label, glyph = "🎬") } +
            APPS.map { (slug, label) -> CsBrowse.Section("source/$slug", label, english = label, glyph = "📱") },
    ) { id, _, query, page ->
        if (query.isNotBlank()) searchPage(query, page)
        else listPage(id, page)
    }

    // The site's own home rows. On CloudStream the Categories row comes first.
    override val mainPage = browse.mainPage(
        listOf(
            MainPageData("New Releases", "category/new-releases"),
            MainPageData("Trending Now", "category/trending"),
            MainPageData("Most Watched", "category/popular"),
            MainPageData("Revenge & Payback", "category/revenge"),
            MainPageData("Romance & Sweet Love", "category/romance"),
            MainPageData("CEO & Billionaire", "category/ceo-billionaire"),
            MainPageData("Rise & Comeback", "category/rise-comeback"),
        ),
    )

    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    private suspend fun page(path: String): String {
        val res = app.get(mainUrl + path, headers = headers, timeout = 30L)
        if (!res.isSuccessful) throw ErrorLoadingException("DramaExpress answered ${res.code}")
        return res.text
    }

    /** One page of a list (category/… or source/…) and whether it has more. */
    private suspend fun listPage(path: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val html = page(if (page <= 1) "/$path" else "/$path/page/$page")
        return cards(html) to html.contains("/$path/page/${page + 1}\"")
    }

    // ---------------------------------------------------------------- lists

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: com.csasian.shared.CsMore.wrap(this, request, page, run {
            val (items, more) = listPage(request.data, page)
            newHomePageResponse(HomePageList(request.name, items), more)
        })

    override suspend fun quickSearch(query: String): List<SearchResponse> = searchPage(query, 1).first

    /**
     * The site's search reads titles and what they're about ("revenge": about 8,900 titles, 24 a page). Apps that
     * ask once get the first [ONCE_PAGES] pages; CloudStream asks page by page as the list is scrolled.
     */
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

    /** Page [page] of the site's search and whether it has another. */
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val q = URLEncoder.encode(query.trim().ifEmpty { return emptyList<SearchResponse>() to false }, "UTF-8")
        val html = page(if (page <= 1) "/search?q=$q" else "/search?q=$q&page=$page")
        return cards(html) to html.contains("page=${page + 1}\"")
    }

    private fun cards(html: String): List<SearchResponse> =
        CARD.findAll(html).map { m -> m.groupValues[2] to m }.distinctBy { it.first }.map { (slug, m) ->
            val title = unescape(m.groupValues[1])
            newTvSeriesSearchResponse(title, "$mainUrl/series/$slug", TvType.AsianDrama) {
                posterUrl = csPoster(unescape(m.groupValues[3]))
            }
        }.toList()

    // ---------------------------------------------------------------- a series

    override suspend fun load(url: String): LoadResponse {
        browse.load(url)?.let { return it }
        val html = page(url.removePrefix(mainUrl))
        val book = BOOK.find(html)?.groupValues?.get(1) ?: throw ErrorLoadingException("Series not found")
        val ogTitle = meta(html, "og:title").orEmpty()
        val count = EPISODES.find(ogTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val title = ogTitle.substringBefore(" - Watch All").substringBefore(" | DramaExpress").ifBlank { url.substringAfterLast('/') }
        val episodes = (1..count).map { n -> newEpisode("$mainUrl/episode/$book/$n") { name = "Episode $n"; episode = n } }
        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            posterUrl = csPoster(meta(html, "og:image"))
            plot = meta(html, "og:description")
            recommendations = cards(html).filter { it.url != url }.take(24)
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
        return CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
            val (book, n) = data.trimEnd('/').split('/').takeLast(2).let { it[0] to it[1] }
            // Both answers are asked for. Since 2026-12-13 the refreshed one (refresh=1) gives DramaBox's scrambled
            // file, while the plain one gives its playable MP4; but the plain one can hold links that have already
            // expired (JoyReels), which the refreshed one renews. Expired, scrambled and duplicate links are left out,
            // and the site's own HLS copies (pl.shortdizilab.com, now behind a Cloudflare check) come last.
            suspend fun source(refresh: Boolean) = runCatching {
                val q = if (refresh) "lang=en&refresh=1" else "lang=en"
                mapper.readTree(app.get("$mainUrl/api/episode-source/$book/$n?$q", headers = headers, timeout = 30L).text).get("descriptor")
            }.getOrNull()?.takeIf { it.get("chain")?.size() ?: 0 > 0 }
            val answers = kotlinx.coroutines.coroutineScope {
                listOf(async { source(false) }, async { source(true) }).map { it.await() }
            }.filterNotNull()
            val d = answers.firstOrNull() ?: return@loadLinks false
            class Found(val label: String, val url: String, val hls: Boolean, val quality: Int, val file: String)
            val links = ArrayList<Found>()
            for (answer in answers) answer.get("chain")?.forEach { s ->
                val kind = s.text("type")
                val app = s.text("source") ?: "DramaExpress"
                val byQuality = s.get("encByQuality")?.fields()?.asSequence()?.mapNotNull { (q, v) -> q.toIntOrNull()?.let { it to v.asText() } }?.toList().orEmpty()
                val all = byQuality.ifEmpty { listOfNotNull(s.text("enc")?.let { 0 to it }) }
                for ((quality, enc) in all.sortedByDescending { it.first }) {
                    val raw = open(enc) ?: continue
                    // ShortTV's scrambled HLS ("hls-enc") plays through our own small server (ShortTvRelay), which
                    // unscrambles it; its links may have expired, the site's relay serves them anyway. Not when casting:
                    // a TV can't reach that server on this device.
                    // DramaBox's scrambled MP4 files (.encrypt.mp4) are unscrambled by the same server (DramaBoxMp4).
                    val scrambled = kind == "hls-enc"
                    val scrambledMp4 = ".encrypt." in raw
                    if ((scrambled || scrambledMp4) && isCasting) continue
                    if (scrambledMp4 && DramaBoxMp4.master(raw) == null) continue
                    if (!scrambled && expired(raw)) continue
                    val link = when {
                        scrambled -> ShortTvRelay.playUrl(raw)
                        scrambledMp4 -> ShortTvRelay.mp4Url(raw)
                        else -> raw
                    }
                    if (links.any { it.url == link }) continue
                    // The two answers sign the same file differently.
                    if (scrambledMp4 && links.any { it.file == raw.substringBefore('?') }) continue
                    val hls = kind == "hls" || scrambled || ".m3u8" in raw
                    links += Found(listOfNotNull(app, quality.takeIf { it > 0 }?.let { "${it}p" }, if (hls) "HLS" else null).joinToString(" "), link, hls, quality, raw.substringBefore('?'))
                }
            }
            val (gated, direct) = links.partition { "pl.shortdizilab.com" in it.url }
            for (f in direct + gated) {
                callback(
                    newExtractorLink(name, f.label, f.url, if (f.hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                        this.quality = f.quality
                        this.headers = mapOf("User-Agent" to USER_AGENT)
                    },
                )
            }
            val found = links.isNotEmpty()
            d.get("subtitle")?.let { s ->
                val url = s.text("enc")?.let(::open) ?: return@let
                val language = when (s.text("language")?.lowercase()) { null, "", "en" -> "English"; else -> s.text("language")!! }
                subtitleCallback(newSubtitleFile(language, url))
            }
            found
        }
    }

    /** Whether a signed link's expiry time (auth_key=TS-…, Expires=TS, expiredTime=TS) has passed. */
    private fun expired(link: String): Boolean {
        val ts = Regex("""[?&](?:auth_key=(\d{10})-|[Ee]xpires=(\d{10})\b|expiredTime=(\d{10})\b)""").find(link)
            ?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toLongOrNull() ?: return false
        return ts < System.currentTimeMillis() / 1000
    }

    /** An encrypted address from the site: AES-GCM, a 12-byte nonce first. Null if it doesn't open. */
    private fun open(enc: String): String? = try {
        val all = CsBase64.decode(enc)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY, "AES"), GCMParameterSpec(128, all, 0, 12))
        String(cipher.doFinal(all, 12, all.size - 12), Charsets.UTF_8).trim().takeIf { it.startsWith("http") }
    } catch (_: Throwable) {
        null
    }

    // ---------------------------------------------------------------- bits

    private fun JsonNode.text(k: String): String? = get(k)?.takeIf { !it.isNull }?.asText()?.trim()?.ifEmpty { null }

    private fun meta(html: String, property: String): String? =
        Regex("""<meta (?:property|name)="${Regex.escape(property)}" content="([^"]*)"""").find(html)?.groupValues?.get(1)?.let(::unescape)?.ifBlank { null }

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&#x27;", "'").replace("&#39;", "'").replace("&quot;", "\"")
        .replace("&lt;", "<").replace("&gt;", ">").trim()

    companion object {
        /** Search pages fetched at once for apps that ask for search results only once (24 titles each). */
        private const val ONCE_PAGES = 5
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        /** The key the site's own player opens its addresses with. */
        private val KEY = CsBase64.decode("QC6Ir2trghxRAyyyWZEOEFR4GgLhnfQ4A19I3QBlQkc=")

        private val CARD = Regex("""aria-label="([^"]+)" href="/series/([a-z0-9-]+)"><img[^>]*?src="([^"]+)"""")
        private val BOOK = Regex("""bookId\\":\\"([^"\\]+)""")
        private val EPISODES = Regex("""Watch All (\d+) Episodes""")

        // The site's genres (its Categories page), in its own words.
        private val CATEGORIES = listOf(
            "popular" to "Most Watched",
            "revenge" to "Revenge & Payback",
            "rise-comeback" to "Rise & Comeback",
            "hidden-identity" to "Hidden Identity",
            "second-chance" to "Second Chance & Rebirth",
            "romance" to "Romance & Sweet Love",
            "enemies-to-lovers" to "Enemies to Lovers",
            "marriage-love" to "Marriage & Love",
            "ceo-billionaire" to "CEO & Billionaire",
            "rich-family" to "Rich Family & Elite",
            "strong-women" to "Strong Women",
            "family-drama" to "Family Drama",
            "modern-drama" to "Modern Drama",
            "historical" to "Historical & Period",
            "fantasy" to "Fantasy & Supernatural",
            "powerful-hero" to "Powerful Hero",
            "adored" to "Adored & Pampered",
            "anime" to "Anime",
            "new-releases" to "New Releases",
            "trending" to "Trending Now",
            "mafia" to "Mafia",
            "regret" to "Regret & Too Late",
            "mystery-suspense" to "Mystery & Suspense",
            "dark-romance" to "Dark Romance",
            "divorce-remarriage" to "Divorce & Remarriage",
            "reunion" to "Reunion",
            "youth-campus" to "Youth & Campus",
            "pregnancy-babies" to "Pregnancy & Babies",
            "harem-polyamory" to "Harem & Polyamory",
            "system" to "System",
            "bl-lgbtq" to "BL & LGBTQ+",
        )

        // Its apps with 500+ titles (its Sources page), most first.
        private val APPS = listOf(
            "shorttv" to "ShortTV",
            "netshort" to "NetShort",
            "mydramawave" to "MyDramaWave",
            "blinkdrama" to "BlinkDrama",
            "dramabox" to "DramaBox",
            "yourchannel" to "YourChannel",
            "pinedrama" to "PineDrama",
            "idrama" to "IDrama",
            "kalostv" to "KalosTV",
            "shortwave" to "ShortWave",
            "goodshort" to "GoodShort",
            "freereels" to "FreeReels",
            "reelshort" to "Reelshort",
            "stardust" to "Stardust",
            "moboreels" to "MoboReels",
            "flickreels" to "FlickReels",
            "joyreels" to "JoyReels",
            "storeel" to "StoreEl",
            "cinerrashort" to "CinerraShort",
            "rivoshort" to "RivoShort",
            "loopshort" to "LoopShort",
            "miraluneshort" to "MiraLuneShort",
            "bibishort" to "BibiShort",
            "livoshort" to "LivoShort",
            "storyreel" to "StoryReel",
            "toonshort" to "ToonShort",
            "sarostv" to "SarosTV",
            "topflicks" to "TopFlicks",
            "starshort" to "StarShort",
            "happyshort" to "HappyShort",
            "sodatv" to "SodaTV",
            "pagejoytv" to "PageJoyTV",
            "reelaistore" to "ReelAIStore",
            "cinerratv" to "CinerraTV",
            "vigloo" to "Vigloo",
            "readshort" to "ReadShort",
            "dramashine" to "DramaShine",
            "joyshort" to "JoyShort",
            "toonscroll" to "ToonScroll",
            "sixthshort" to "SixthShort",
        )
    }
}
