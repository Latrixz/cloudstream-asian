package com.dramadunyam

import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder

/**
 * DramaDünyam (dramadunyam.com) gathers short dramas from the short-drama apps. Its pages sit behind a
 * Cloudflare check, but the site's own JSON API doesn't:
 *  - GET /api/config hands out the "watch ticket" cookie (dd_bilet) every other call needs; without it,
 *    or when it has gone stale (the device's address changed), the API answers 412 {"error":"bilet"}.
 *  - /api/series?type={key}&page=&limit=&lang=en: the site's lists (/api/types names them):
 *    yeni (new), populer, bugun (today), bu-ay (this month), dublaj (dubbed), tumu (all).
 *  - /api/search?q=&page=&lang=en, and /api/series/{id}?lang=en for one series (episodes are 1..total).
 *  - /play/{id}/{episode}: the episode's stream {type, url, altyazilar:[{dil, src}]}; 202/503 = busy, try
 *    again shortly; 402 = for the site's VIP members; 404/410 = the site doesn't have that episode.
 *  - /api/listeler: lists made by the site's viewers, most liked first; /api/liste/{id} has one's series (diziler).
 *  - /api/premium-kilit: the apps whose series are VIP after the first few episodes (18+ ones).
 * Every call says which language its titles are in (lang=en, lang=id, …): the site keeps a catalogue per
 * language, each with its own lists, genres and viewer lists. [Edition] holds one language's words.
 *
 * Title URLs are {mainUrl}/{lang}/series/{id}; episode data is {mainUrl}/play/{id}/{n}.
 */
class DramadunyamProvider : DramadunyamBase(Edition.ENGLISH)

/** The Indonesian catalogue: Indonesian subtitles or dubbing ("Sulih Suara"). */
class DramadunyamIndoProvider : DramadunyamBase(Edition.INDONESIAN)

/** One of the site's languages: its catalogue and the site's own words for it. */
class Edition(
    val code: String,
    val name: String,
    /** Home rows (label to the site's list key), in the site's words; lists empty in a language are left out. */
    val rows: List<Pair<String, String>>,
    val all: String,
    val dubbed: String,
    val lists: String,
    val genre: String,
    val genres: List<Pair<String, String>>,
    /** The apps with the most series in this language, most first. */
    val platforms: List<String>,
    val episode: (Int) -> String,
    val from: (String) -> String,
    val vipNote: (shown: Int, total: Int) -> String,
    val vipOnly: String,
    val missing: String,
    /** What the site adds to a dubbed title, "(Dubbed)" or "(Sulih Suara)". */
    val dubMark: String,
) {
    companion object {
        val ENGLISH = Edition(
            "en", "DramaDünyam Shorts",
            listOf(
                "Newly Added" to "yeni", "Dubbed Series" to "dublaj", "Most Watched Today" to "bugun",
                "Most Watched This Month" to "bu-ay", "Popular Series" to "populer",
            ),
            all = "All Series", dubbed = "Dubbed Series", lists = "Lists", genre = "Genre",
            genres = listOf(
                "modern" to "Modern", "revenge" to "Revenge", "romance" to "Romance", "hidden-identity" to "Hidden Identity",
                "fantasy" to "Fantasy", "billionaire" to "Billionaire", "ceo" to "CEO", "betrayal" to "Betrayal",
                "rebirth" to "Rebirth", "love-after-marriage" to "Love After Marriage", "second-chance" to "Second Chance",
                "time-travel" to "Time Travel", "werewolf" to "Werewolf", "mafia" to "Mafia", "historical" to "Historical",
                "family" to "Family", "sweet-romance" to "Sweet Romance", "forbidden-love" to "Forbidden Love",
                "underdog-rise" to "Underdog Rise", "strong-heroine" to "Strong Heroine", "mystery" to "Mystery", "anime" to "Anime",
            ),
            // The apps on the site's Platforms page with 300+ English series (VIP-locked ones left out).
            platforms = listOf(
                "NetShort", "DramaWave", "PineDrama", "DramaBox", "ReelShort", "GoodShort", "iDrama", "ShortMax", "FreeReels",
                "VibeShort", "MeloShort", "ShortWave", "Storyreel", "HappyShort", "FlickReels", "StarDust", "LuminaReels",
                "MoboReels", "SnackShort", "AnyReel", "FlareFlow", "BlinkDrama", "ToonShort", "Reelife", "ShotShort", "SarosTV",
                "WinkNovel", "SixthShort", "BonusTV", "SerialPlus", "FlexTV", "ShortBox", "RapidTV", "KalosTV", "DramaShorts",
                "CubeTV", "MiniShort", "Vigloo", "DramaBite", "RadReels", "LoveShots", "Playlet", "flickshort", "StarShort", "Shortical",
            ),
            episode = { "Episode $it" },
            from = { "From $it." },
            vipNote = { shown, total -> "Only the first $shown of $total episodes are free on DramaDünyam; the rest are for its VIP members." },
            vipOnly = "This episode is for DramaDünyam's VIP members",
            missing = "DramaDünyam doesn't have this episode",
            dubMark = "Dubbed",
        )

        // The site's own Indonesian words: its list names (/api/types?lang=id), genres (/api/tags?lang=id) and
        // "daftar komunitas" (its viewer lists' page). Popular and This Month are empty in Indonesian.
        val INDONESIAN = Edition(
            "id", "DramaDünyam Indo",
            listOf("Baru Ditambahkan" to "yeni", "Serial Dubbing" to "dublaj", "Paling Banyak Ditonton Hari Ini" to "bugun"),
            all = "Semua Serial", dubbed = "Serial Dubbing", lists = "Daftar Komunitas", genre = "Genre",
            genres = listOf(
                "balas-dendam" to "Balas Dendam", "romantis" to "Romantis", "keluarga" to "Keluarga", "fantasi" to "Fantasi",
                "drama" to "Drama", "aksi" to "Aksi", "ceo" to "CEO", "miliarder" to "Miliarder",
                "identitas-tersembunyi" to "Identitas Tersembunyi", "pengkhianatan" to "Pengkhianatan",
                "pahlawan-wanita-kuat" to "Pahlawan Wanita Kuat", "cinta-setelah-menikah" to "Cinta Setelah Menikah",
                "cinta-segitiga" to "Cinta Segitiga", "reinkarnasi" to "Reinkarnasi", "terlahir-kembali" to "Terlahir Kembali",
                "mafia" to "Mafia", "misteri" to "Misteri", "miskin-jadi-kaya" to "Miskin Jadi Kaya",
                "kesempatan-kedua" to "Kesempatan Kedua", "kekuatan-super" to "Kekuatan Super", "kehidupan-kota" to "Kehidupan Kota",
            ),
            // The apps with 150+ Indonesian series (VIP-locked ones left out).
            platforms = listOf(
                "DramaWave", "NetShort", "PineDrama", "FreeReels", "ReelShort", "LuminaReels", "FlickReels", "Reelife", "DramaBox",
                "GoodShort", "iDrama", "SnackShort", "MoboReels", "StarDust", "ShortMax", "FlexTV", "ToonShort", "ShotShort",
                "SerialPlus", "SarosTV", "Vigloo", "MeloShort", "ReelBuzz", "FlareFlow", "RadReels", "HappyShort", "CubeTV",
                "My Drama", "Luzicine", "DramaBite", "Storyreel", "VibeShort", "BonusTV", "RapidTV", "MicroDrama", "DramaRush",
                "Playlet", "Relala",
            ),
            episode = { "Episode $it" },
            from = { "Dari $it." },
            vipNote = { shown, total -> "Hanya $shown dari $total episode yang gratis di DramaDünyam; sisanya untuk anggota VIP." },
            vipOnly = "Episode ini khusus anggota VIP DramaDünyam",
            missing = "DramaDünyam tidak punya episode ini",
            dubMark = "Sulih Suara",
        )
    }
}

abstract class DramadunyamBase(private val ed: Edition) : MainAPI() {
    override var mainUrl = "https://dramadunyam.com"
    override var name = ed.name
    override var lang = ed.code
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.AsianDrama)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val mapper = ObjectMapper()

    // The site's most used genres (its tags), by its own names.
    private val genreFilter = CsCategories.Filter(GENRE, ed.genre, ed.genres.map { (slug, label) -> CsCategories.Option(slug, label) })

    /**
     * Category browsing (shared/CsBrowse.kt), as the site's own Platforms and Genres pages: every series,
     * the dubbed ones, then one section per app (most series first; the VIP-locked apps stay out), each with
     * the site's main genres as a filter and a search within it. The site lists newest first; it has no
     * other real sort.
     */
    private val browse = CsBrowse(
        this, name,
        listOf(
            CsBrowse.Section(ALL, ed.all, english = "All Series", glyph = "🎬", filters = listOf(genreFilter)),
            CsBrowse.Section(DUBBED_SECTION, ed.dubbed, english = "Dubbed Series", glyph = "🎙️", filters = listOf(genreFilter)),
        ) + ed.platforms.map { CsBrowse.Section(it, it, english = it, glyph = "📱", filters = listOf(genreFilter)) },
    ) { id, filters, query, page ->
        val q = buildString {
            append("/api/series?page=").append(page).append("&limit=").append(CATEGORY_PAGE).append("&lang=").append(ed.code)
            when (id) {
                ALL -> append("&sort=yeni")
                DUBBED_SECTION -> append("&type=dublaj")
                else -> append("&sort=yeni&platform=").append(URLEncoder.encode(id, "UTF-8"))
            }
            filters[GENRE]?.let { append("&tag=").append(URLEncoder.encode(it, "UTF-8")) }
            query.trim().takeIf { it.isNotEmpty() }?.let { append("&q=").append(URLEncoder.encode(it, "UTF-8")) }
        }
        val o = json(q)
        cards(o.get("data")) to (page < (o.get("pages")?.asInt(1) ?: 1))
    }

    // The site's own names for its lists. On CloudStream the Categories row comes first. Last, the lists made
    // by the site's viewers, most liked first: each one a row of its own.
    override val mainPage = browse.mainPage(ed.rows.map { (label, key) -> MainPageData(label, key) } + MainPageData(ed.lists, LISTS))

    // Categories SkyStream Dev shows itself (shared/CsCategories.kt); the engine finds these by name.
    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    // ---------------------------------------------------------------- the ticket

    private val lock = Mutex()
    private var ticket: String? = null
    private var locked: Set<String>? = null
    private var free = 3

    private suspend fun ticket(renew: Boolean = false): String? = lock.withLock {
        if (!renew) ticket?.let { return@withLock it }
        val res = app.get("$mainUrl/api/config", headers = mapOf("User-Agent" to userAgent))
        ticket = res.cookies["dd_bilet"] ?: Regex("""dd_bilet=([^;]+)""").find(res.headers.values("Set-Cookie").joinToString("\n"))?.groupValues?.get(1)
        ticket
    }

    private fun headers(t: String?, extra: Map<String, String> = emptyMap()) =
        mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/", "Accept" to "application/json") +
            (if (t != null) mapOf("Cookie" to "dd_bilet=$t") else emptyMap()) + extra

    /** [path]'s answer and its status, getting a fresh ticket once if the site says it is missing or stale. */
    private suspend fun ask(path: String, extra: Map<String, String> = emptyMap()): Pair<Int, JsonNode?> {
        var t = ticket()
        repeat(2) { attempt ->
            val res = app.get(mainUrl + path, headers = headers(t, extra), timeout = 30L)
            val body = res.text
            if (res.code == 412 && attempt == 0) { t = ticket(renew = true); return@repeat }
            return res.code to runCatching { mapper.readTree(body) }.getOrNull()
        }
        return 412 to null
    }

    private suspend fun json(path: String): JsonNode =
        ask(path).second ?: throw ErrorLoadingException("DramaDünyam didn't answer")

    /** The apps whose series are VIP on the site after the first few episodes. */
    private suspend fun lockedApps(): Set<String> {
        locked?.let { return it }
        val o = runCatching { json("/api/premium-kilit") }.getOrNull()
        free = o?.get("ucretsiz")?.asInt(3) ?: 3
        return (o?.get("platformlar")?.mapNotNull { key(it.asText()).ifBlank { null } }?.toSet() ?: emptySet()).also { locked = it }
    }

    private suspend fun isLocked(item: JsonNode) = item.text("platform")?.let { key(it) in lockedApps() } == true

    /** "My Muse" and "mymuse" are the same app to the site. */
    private fun key(app: String) = app.lowercase().filter { it.isLetterOrDigit() }

    // ---------------------------------------------------------------- lists

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: com.csasian.shared.CsMore.wrap(this, request, page, mainPageOwn(page, request))

    private suspend fun mainPageOwn(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == LISTS) return communityLists(page)
        val o = json("/api/series?type=${request.data}&page=$page&limit=48&lang=${ed.code}")
        val items = cards(o.get("data"))
        val pages = o.get("pages")?.asInt(1) ?: 1
        return newHomePageResponse(HomePageList(request.name, items), page < pages)
    }

    /** The most liked viewer lists (/api/listeler, already in that order), each with its series. */
    private suspend fun communityLists(page: Int): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList<HomePageList>(), false)
        val lists = json("/api/listeler?lang=${ed.code}").get("listeler")
            ?.filter { (it.get("dizi_sayisi")?.asInt(0) ?: 0) >= 5 }?.take(LIST_ROWS) ?: emptyList()
        val rows = coroutineScope {
            lists.map { l ->
                async {
                    val name = l.text("ad") ?: return@async null
                    val items = runCatching { cards(json("/api/liste/${l.text("id")}?lang=${ed.code}").get("diziler")) }.getOrNull()
                    if (items.isNullOrEmpty()) null else HomePageList(name, items)
                }
            }.awaitAll().filterNotNull()
        }
        return newHomePageResponse(rows, false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().ifEmpty { return emptyList() }
        return cards(json("/api/search?q=${URLEncoder.encode(q, "UTF-8")}&page=1&lang=${ed.code}").get("data"))
    }

    // Series that are mostly VIP on the site (only their first few episodes play) are left out of lists.
    private suspend fun cards(list: JsonNode?): List<SearchResponse> =
        list?.filter { !isLocked(it) }?.mapNotNull { card(it) } ?: emptyList()

    private fun card(i: JsonNode): SearchResponse? {
        val id = i.text("id") ?: return null
        val title = cleanTitle(i.text("title") ?: return null)
        return newTvSeriesSearchResponse(title, "$mainUrl/${ed.code}/series/$id", typeOf(title)) {
            posterUrl = csPoster(cover(i, "480"))
            posterHeaders = posterHeaders()
        }
    }

    // ---------------------------------------------------------------- a series

    override suspend fun load(url: String): LoadResponse {
        browse.load(url)?.let { return it }
        val id = url.trimEnd('/').substringAfterLast('/').substringBefore('?')
        val d = json("/api/series/${URLEncoder.encode(id, "UTF-8")}?lang=${ed.code}")
        if (d.text("id") == null) throw ErrorLoadingException("Series not found")
        val title = cleanTitle(d.text("title") ?: "")
        val total = listOf("available_episodes", "episodes_in_db", "total_episodes").mapNotNull { d.get(it)?.asInt(0)?.takeIf { n -> n > 0 } }.firstOrNull() ?: 0
        val vip = isLocked(d)
        val shown = if (vip) minOf(total, free) else total
        val sid = d.text("id")!!
        val episodes = (1..shown).map { n ->
            newEpisode("$mainUrl/play/$sid/$n") {
                name = ed.episode(n)
                episode = n
            }
        }
        val app = d.text("platform")
        val tags = (listOfNotNull(app, d.text("genre")) + (d.get("tags")?.mapNotNull { it.text("name") } ?: emptyList())).distinct()
        return newTvSeriesLoadResponse(title, url, typeOf(title), episodes) {
            posterUrl = csPoster(cover(d, "720"))
            posterHeaders = posterHeaders()
            plot = listOfNotNull(
                d.text("description"),
                app?.let { ed.from(it) },
                if (vip && total > shown) ed.vipNote(shown, total) else null,
            ).joinToString("\n\n").ifBlank { null }
            this.tags = tags
            recommendations = d.get("similar")?.filter { !isLocked(it) }?.mapNotNull { card(it) }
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
        return loadLinksOwn(data, subtitleCallback, callback)
    }

    private suspend fun loadLinksOwn(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        val path = data.removePrefix(mainUrl)
        var answer: Pair<Int, JsonNode?> = 0 to null
        // Busy (202 / 503 "try again"): the site is fetching the episode from its app; it says when to come back.
        for (attempt in 0 until 4) {
            answer = ask(path, mapOf("X-DD-Native-MP4" to "1"))
            val retry = answer.first == 202 || (answer.first == 503 && answer.second?.get("retryable")?.asBoolean(false) == true)
            if (!retry) break
            delay(((answer.second?.get("retry_after")?.asInt(2) ?: 2).coerceIn(1, 4)) * 1000L)
        }
        val (code, o) = answer
        when (code) {
            402 -> throw ErrorLoadingException(ed.vipOnly)
            404, 410 -> throw ErrorLoadingException(ed.missing)
        }
        val link = o?.text("url") ?: return@loadLinks false
        o.get("altyazilar")?.forEach { s ->
            val src = s.text("src") ?: return@forEach
            subtitleCallback(newSubtitleFile(language(s.text("dil")), src))
        }
        val hls = o.text("type") == "hls" || link.contains(".m3u8")
        callback(
            newExtractorLink(name, name, link, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                referer = "$mainUrl/"
                headers = mapOf("User-Agent" to userAgent)
            },
        )
        true
    }

    // ---------------------------------------------------------------- bits

    private fun JsonNode.text(k: String): String? = get(k)?.takeIf { !it.isNull }?.asText()?.trim()?.ifEmpty { null }

    /**
     * A cover's address. Most are on dramaflix.net; some are the site's own paths: "/covers/k/dfx-{hash}-{size}.webp"
     * is dramaflix.net's picture again (used from there), "/covers/native-….webp" only the site has, and the
     * placeholder means none. The site's own pictures sit behind Cloudflare, which turns away a bare
     * "Mozilla/5.0" user agent, so posters always go with a full one (see posterHeaders).
     */
    private fun cover(i: JsonNode, size: String): String? {
        val c = i.get("cover_variants")?.text(size) ?: i.text("cover") ?: return null
        if ("placeholder" in c) return null
        DFX.find(c)?.let { return "https://dramaflix.net/dfl-media/img/covers/${it.groupValues[1]}/${it.groupValues[2]}.webp" }
        return if (c.startsWith("/")) mainUrl + c else c
    }

    private fun posterHeaders() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")

    /** "Married to the Billionaire in Disguise(Dubbed)" → "… Disguise (Dubbed)"; "…(Sulih Suara)" likewise. */
    private fun cleanTitle(t: String) =
        t.replace(Regex("""\s*\((Dubbed|Dublajlı|Sulih Suara)\)\s*$""", RegexOption.IGNORE_CASE), " (${ed.dubMark})").trim()

    private fun typeOf(title: String) = if (DUBBED.containsMatchIn(title)) TvType.AsianDrama else TvType.TvSeries

    private fun language(code: String?) = when (code?.lowercase()?.substringBefore('-')) {
        null, "", "en" -> "English"
        "tr" -> "Turkish"
        "es" -> "Spanish"
        "pt" -> "Portuguese"
        "de" -> "German"
        "fr" -> "French"
        "id", "in" -> "Indonesian"
        "th" -> "Thai"
        "vi" -> "Vietnamese"
        "ar" -> "Arabic"
        "ko" -> "Korean"
        "ja" -> "Japanese"
        "zh" -> "Chinese"
        else -> code
    }

    companion object {
        private const val LISTS = "lists"
        private const val ALL = "all"
        private const val DUBBED_SECTION = "dubbed"
        private const val GENRE = "genre"
        private const val CATEGORY_PAGE = 48
        private val DFX = Regex("""/covers/(?:k/)?dfx-([0-9a-f]+)-(\d+)\.webp""")

        private const val LIST_ROWS = 8
        private val DUBBED = Regex("""\(Dubbed\)|\[ENG DUB]|\(Sulih Suara\)""", RegexOption.IGNORE_CASE)
    }
}
