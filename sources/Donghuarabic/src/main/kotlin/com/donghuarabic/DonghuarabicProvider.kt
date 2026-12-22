package com.donghuarabic

import com.csasian.shared.CsMore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * دونغهوا عربي (donghuarabic.com): Chinese donghua with Arabic subtitles.
 *
 * The site is a React app on Supabase. Its data is read the way its own pages read it: the Supabase REST API with the
 * site's public key, both taken from the site's own script at first use (so a new key on the site is picked up by
 * itself). Tables: `anime` (shows: titles, cover, genres, status ongoing / completed / movie / coming_soon, flags)
 * and `episodes` (`video_sources` / `download_sources`: each a name and either a link or the embed code the site
 * pastes into its page; `episode_end` when one video holds several episodes; `content_type` "trailer" for a PV).
 *
 * Servers: Rumble (its public embed data: HLS up to 1440p), Dailymotion and ok.ru (CloudStream's own readers),
 * BitChute (its embed page's MP4), Mux (open HLS), Odysee (its public `get` API), and others through CloudStream's
 * readers. MEGA (end-to-end encrypted) is left out.
 */
class DonghuarabicProvider : MainAPI() {
    override var mainUrl = "https://www.donghuarabic.com"
    override var name = "دونغهوا عربي Donghuarabic"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val json = ObjectMapper()

    /** The site's own section names. */
    override val mainPage = mainPageOf(
        "order=updated_at.desc" to "أحدث الأعمال",
        "is_popular=eq.true&order=updated_at.desc" to "الأعمال الشائعة",
        "order=views_total.desc" to "الأكثر مشاهدة",
        "status=eq.ongoing&order=updated_at.desc" to "مستمر",
        "status=eq.completed&order=updated_at.desc" to "مكتمل",
        "status=eq.movie&order=updated_at.desc" to "أفلام",
    )

    @Volatile private var base: String? = null
    @Volatile private var key: String? = null

    /** The site's Supabase address and public key, from its own script. */
    private suspend fun setup() {
        if (base != null && key != null) return
        val html = app.get("$mainUrl/", headers = mapOf("User-Agent" to UA)).text
        val script = Regex("""/assets/index-[A-Za-z0-9_\-]+\.js""").find(html)?.value ?: throw ErrorLoadingException("دونغهوا عربي لا يستجيب")
        val js = app.get(mainUrl + script, headers = mapOf("User-Agent" to UA)).text
        base = Regex("""https://[a-z0-9]+\.supabase\.co""").find(js)?.value
        key = Regex("""eyJ[A-Za-z0-9_\-]{20,}\.[A-Za-z0-9_\-]{20,}\.[A-Za-z0-9_\-]{10,}""").find(js)?.value
        if (base == null || key == null) throw ErrorLoadingException("دونغهوا عربي لا يستجيب")
    }

    private suspend fun rest(path: String): JsonNode {
        setup()
        val text = app.get("$base/rest/v1/$path", headers = mapOf("apikey" to key!!, "Authorization" to "Bearer $key", "User-Agent" to UA)).text
        return json.readTree(text)
    }

    private val fields = "id,title,title_en,cover_image,status,slug"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rows = rest("anime?select=$fields&is_published=eq.true&status=neq.coming_soon&${request.data}&limit=$PAGE&offset=${(page - 1) * PAGE}")
        val items = rows.mapNotNull { card(it) }
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, items.size >= PAGE))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().replace(Regex("""[,()*]"""), " ").trim()
        if (q.isEmpty()) return emptyList()
        val like = URLEncoder.encode("*$q*", "UTF-8")
        return rest("anime?select=$fields&is_published=eq.true&or=(title.ilike.$like,title_en.ilike.$like)&order=updated_at.desc&limit=60").mapNotNull { card(it) }
    }

    private fun card(a: JsonNode): SearchResponse? {
        val id = text(a, "id") ?: return null
        val title = display(a) ?: return null
        val cover = text(a, "cover_image")
        return if (text(a, "status") == "movie") newMovieSearchResponse(title, "$mainUrl/anime/$id", TvType.AnimeMovie) { posterUrl = cover }
        else newAnimeSearchResponse(title, "$mainUrl/anime/$id", TvType.Anime) { posterUrl = cover }
    }

    /** "Arabic title (English title)", as both are shown on the site. */
    private fun display(a: JsonNode): String? {
        val ar = text(a, "title") ?: return text(a, "title_en")
        val en = text(a, "title_en")
        return if (en == null || en.equals(ar, ignoreCase = true)) ar else "$ar ($en)"
    }

    override suspend fun load(url: String): LoadResponse {
        CsMore.load(this, url)?.let { return it }
        val id = url.substringAfter("/anime/").substringBefore('/').substringBefore('?').trim()
        if (id.isEmpty()) throw ErrorLoadingException("العمل غير موجود")
        val filter = if (Regex("""^[0-9a-f\-]{36}$""").matches(id)) "id=eq.$id" else "slug=eq.${URLEncoder.encode(id, "UTF-8")}"
        val a = rest("anime?select=*&$filter&limit=1").path(0)
        val animeId = text(a, "id") ?: throw ErrorLoadingException("العمل غير موجود")
        val title = display(a) ?: throw ErrorLoadingException("العمل غير موجود")
        val eps = rest("episodes?select=id,episode_number,episode_end,title,content_type&anime_id=eq.$animeId&is_published=eq.true&order=episode_number.asc&limit=2000")
        val episodes = eps.mapNotNull { e -> episodeOf(e) }
        val poster = text(a, "cover_image")
        val plot = text(a, "description")
        val tags = a.path("genres").mapNotNull { it.asText().trim().takeIf { t -> t.isNotEmpty() } }
        val year = a.path("year").asInt(0).takeIf { it > 0 }
        val rating = a.path("rating").asDouble(0.0).takeIf { it > 0 }
        val link = "$mainUrl/anime/$animeId"
        if (text(a, "status") == "movie" && episodes.size == 1) {
            return newMovieLoadResponse(title, link, TvType.AnimeMovie, episodes.first().data) {
                posterUrl = poster
                backgroundPosterUrl = text(a, "banner_image")
                this.plot = plot
                this.tags = tags
                this.year = year
                rating?.let { score = Score.from10(it) }
            }
        }
        return newAnimeLoadResponse(title, link, TvType.Anime) {
            posterUrl = poster
            backgroundPosterUrl = text(a, "banner_image")
            this.plot = plot
            this.tags = tags
            this.year = year
            showStatus = when (text(a, "status")) { "completed" -> ShowStatus.Completed; "ongoing" -> ShowStatus.Ongoing; else -> null }
            rating?.let { score = Score.from10(it) }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    /**
     * One episode row. Some videos hold several episodes (the site's `episode_end`): named as a range, "الحلقات 7-12".
     * A half episode (6.5) keeps no number of its own, so it doesn't take episode 6's place; a trailer is named إعلان.
     */
    private fun episodeOf(e: JsonNode): Episode? {
        val epId = text(e, "id") ?: return null
        val n = e.path("episode_number").asDouble(0.0)
        val end = e.path("episode_end").asDouble(0.0)
        val trailer = text(e, "content_type") == "trailer"
        val own = text(e, "title")
        val label = when {
            trailer -> if (own != null) "إعلان $own" else "إعلان"
            own != null -> own
            end > n -> "الحلقات ${num(n)}-${num(end)}"
            else -> "الحلقة ${num(n)}"
        }
        val whole = n % 1.0 == 0.0
        return newEpisode(epId) {
            episode = if (!trailer && whole && n > 0) n.toInt() else null
            name = label
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // newEpisode() may turn its data into an address on the site: the episode id is its last part.
        val id = data.substringAfterLast('/').trim()
        val e = rest("episodes?select=video_sources,download_sources&id=eq.$id&limit=1").path(0)
        if (e.isMissingNode) return false
        var found = false
        val seen = HashSet<String>()
        val sources = e.path("video_sources").toList() + e.path("download_sources").toList()
        for (s in sources) {
            val raw = text(s, "url") ?: continue
            val label = text(s, "name")?.trim().orEmpty()
            val ok = runCatching { server(raw, label, seen, subtitleCallback, callback) }.getOrDefault(false)
            if (ok) found = true
        }
        return found
    }

    /** One server entry: a link, or embed code holding one. */
    private suspend fun server(
        raw: String,
        label: String,
        seen: HashSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // Rumble's embed code names its video with "video":"<id>".
        Regex("""["']video["']\s*:\s*["']([A-Za-z0-9]+)["']""").find(raw)?.let { return rumble(it.groupValues[1], seen, callback) }
        val url = Regex("""src=["']([^"']+)["']""").find(raw)?.groupValues?.get(1)?.trim()
            ?: Regex("""https?://[^\s"'<>]+""").find(raw)?.value?.trim()
            ?: return false
        val u = if (url.startsWith("//")) "https:$url" else url
        if (!seen.add(u)) return false
        return when {
            u.contains("mega.nz") -> false
            u.contains("rumble.com/embed/") -> rumble(u.substringAfter("/embed/").substringBefore('/').substringBefore('?'), seen, callback)
            u.contains("dai.ly/") -> loadExtractor("https://www.dailymotion.com/embed/video/" + u.substringAfter("dai.ly/").substringBefore('?'), "$mainUrl/", subtitleCallback, callback)
            u.contains("dailymotion.com") && u.contains("video=") ->
                loadExtractor("https://www.dailymotion.com/embed/video/" + u.substringAfter("video=").substringBefore('&'), "$mainUrl/", subtitleCallback, callback)
            u.contains("ok.ru/video/") -> loadExtractor(u.replace("ok.ru/video/", "ok.ru/videoembed/"), "$mainUrl/", subtitleCallback, callback)
            u.contains("bitchute.com/") -> bitchute(u, label, callback)
            u.contains("player.mux.com/") -> {
                val playback = u.substringAfter("player.mux.com/").substringBefore('?').substringBefore('/')
                callback(newExtractorLink(name, "Mux $label".trim(), "https://stream.mux.com/$playback.m3u8", ExtractorLinkType.M3U8) { quality = Qualities.Unknown.value })
                true
            }
            u.contains("odysee.com/") -> odysee(u, callback)
            else -> loadExtractor(u, "$mainUrl/", subtitleCallback, callback)
        }
    }

    /** Rumble's public embed data: its HLS playlist (all qualities), or its MP4 files. */
    private suspend fun rumble(video: String, seen: HashSet<String>, callback: (ExtractorLink) -> Unit): Boolean {
        if (video.isEmpty() || !seen.add("rumble:$video")) return false
        val d = json.readTree(app.get("https://rumble.com/embedJS/u3/?request=video&ver=2&v=$video", headers = mapOf("User-Agent" to "okhttp/4.12.0")).text)
        val hls = d.path("ua").path("hls").path("auto").path("url").asText("").ifBlank { d.path("u").path("hls").path("url").asText("") }
        if (hls.isNotBlank()) {
            callback(newExtractorLink(name, "Rumble", hls, ExtractorLinkType.M3U8) { quality = Qualities.Unknown.value })
            return true
        }
        var any = false
        d.path("ua").path("mp4").fields().forEach { (q, v) ->
            val file = v.path("url").asText("").takeIf { it.isNotBlank() } ?: return@forEach
            callback(newExtractorLink(name, "Rumble ${q}p", file, ExtractorLinkType.VIDEO) { quality = q.toIntOrNull() ?: Qualities.Unknown.value })
            any = true
        }
        return any
    }

    private suspend fun bitchute(url: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        val html = app.get(url, headers = mapOf("User-Agent" to UA)).text
        val file = Regex("""https://[a-z0-9.\-]+\.bitchute\.com/[^"'\s]+\.mp4""").find(html)?.value ?: return false
        callback(newExtractorLink(name, "BitChute $label".trim(), file, ExtractorLinkType.VIDEO) {
            referer = "https://www.bitchute.com/"
            quality = Qualities.Unknown.value
        })
        return true
    }

    /** Odysee: its public `get` API gives the file for the claim the embed names (`name:claim`). */
    private suspend fun odysee(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        val path = java.net.URLDecoder.decode(url.substringAfter("/embed/", url.substringAfter("odysee.com/")).substringBefore('?'), "UTF-8").removePrefix("$/")
        val uri = "lbry://" + path.replace(':', '#')
        val body = json.writeValueAsString(mapOf("jsonrpc" to "2.0", "method" to "get", "params" to mapOf("uri" to uri, "save_file" to false), "id" to 1))
        val res = app.post(
            "https://api.na-backend.odysee.com/api/v1/proxy?m=get",
            requestBody = body.toRequestBody("application/json".toMediaTypeOrNull()),
            headers = mapOf("User-Agent" to UA),
        ).text
        val file = json.readTree(res).path("result").path("streaming_url").asText("").takeIf { it.isNotBlank() } ?: return false
        callback(newExtractorLink(name, "Odysee", file, ExtractorLinkType.VIDEO) {
            referer = "https://odysee.com/"
            quality = Qualities.Unknown.value
        })
        return true
    }

    private fun num(d: Double): String = if (d % 1.0 == 0.0) d.toInt().toString() else d.toString()

    private fun text(node: JsonNode, k: String): String? =
        node.path(k).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private companion object {
        const val PAGE = 24
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
