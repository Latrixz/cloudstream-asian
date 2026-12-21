package com.donghuaar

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
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * عالم الدونغهوا Donghua Realm (donghua-ar.me): Chinese donghua with Arabic subtitles.
 *
 * The site is a single-page app over a tRPC API (`/api/trpc/<procedure>?input={"json":…}`), which answers when the
 * request carries the site's Referer and `x-trpc-source: client`, as the site's own page sends. Lists: series.latest,
 * series.popular, series.list (the site's المكتملة page keeps the completed ones), series.listByGenre, movies.list;
 * search is globalSearch.search. A series' episodes come from episodes.listBySeries; an episode's servers from
 * episodes.getByNumber.
 *
 * Servers, with the site's own keys (serverControl.getPaused says which are paused or for VIP members only; those
 * are left out, as the site leaves them out for free visitors): server1 `videoUrl` (Gofile direct file, softsub),
 * server2 `videoUrl2` (hardsub; VIP-only at the time of writing), server3 `videoUrl3` (Google Drive or ok.ru), byse
 * `filemoonUrl` and earnvids `earnvidsUrl` (embeds, through the app's own extractors). The VIP server
 * (`vipServerUrl`), Bunny and Telegram are not used, and episodes still exclusive to VIP members are left out.
 */
class DonghuaarProvider : MainAPI() {
    override var mainUrl = "https://donghua-ar.me"
    override var name = "عالم الدونغهوا Donghua Realm"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val json = ObjectMapper()

    private val genres = listOf(
        "action" to "أكشن", "fantasy" to "خيال", "xuanhuan" to "شوانهوان", "adventure" to "مغامرة", "xianxia" to "شيانشيا",
        "mystery" to "غموض", "history" to "تاريخي", "drama" to "دراما", "comedy" to "كوميدي", "sci-fi" to "خيال علمي",
        "romance" to "رومانسي", "wuxia" to "ووشيا", "horror" to "رعب", "strategy" to "استراتيجي", "qihuan" to "تشيهوان",
    )

    override val mainPage = mainPageOf(
        "latest" to "أحدث الإصدارات",
        "popular" to "الشائعة",
        "completed" to "المكتملة",
        "movies" to "الأفلام",
        *genres.map { (slug, label) -> "genre:$slug" to label }.toTypedArray(),
    )

    private suspend fun trpc(procedure: String, input: Any?): JsonNode? {
        val body = json.writeValueAsString(mapOf("json" to input))
        val url = "$mainUrl/api/trpc/$procedure?input=${URLEncoder.encode(body, "UTF-8")}"
        val res = app.get(url, headers = mapOf("Referer" to "$mainUrl/", "x-trpc-source" to "client", "User-Agent" to UA))
        if (!res.isSuccessful) return null
        return runCatching { json.readTree(res.text) }.getOrNull()?.path("result")?.path("data")?.path("json")?.takeIf { !it.isMissingNode && !it.isNull }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = if (page > 1) emptyList() else when (val key = request.data) {
            "latest" -> trpc("series.latest", mapOf("limit" to 50)).cards(false)
            "popular" -> trpc("series.popular", mapOf("limit" to 50)).cards(false)
            "completed" -> trpc("series.list", mapOf("limit" to 100))?.filter { it.path("status").asText() == "completed" }.orEmpty().mapNotNull { card(it, false) }
            "movies" -> trpc("movies.list", emptyMap<String, Any>()).cards(true)
            else -> trpc("series.listByGenre", mapOf("genreSlug" to key.removePrefix("genre:"))).cards(false)
        }
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, false))
    }

    private fun JsonNode?.cards(movie: Boolean): List<SearchResponse> = this?.mapNotNull { card(it, movie) }.orEmpty()

    private fun titleOf(item: JsonNode): String? {
        val ar = text(item, "title")
        val en = text(item, "titleEn")
        return when {
            ar == null -> en
            en == null || en == ar -> ar
            else -> "$ar ($en)"
        }
    }

    private fun card(item: JsonNode, movie: Boolean): SearchResponse? {
        val slug = text(item, "slug") ?: return null
        val title = titleOf(item) ?: return null
        val poster = text(item, "image")
        return if (movie) newMovieSearchResponse(title, "$mainUrl/movies/$slug", TvType.AnimeMovie) { posterUrl = poster }
        else newAnimeSearchResponse(title, "$mainUrl/series/$slug", TvType.Anime) { posterUrl = poster }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        return trpc("globalSearch.search", mapOf("query" to query.trim(), "limit" to 50))?.mapNotNull {
            card(it, it.path("type").asText() == "movie")
        }.orEmpty()
    }

    override suspend fun load(url: String): LoadResponse {
        CsMore.load(this, url)?.let { return it }
        val slug = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        if (url.contains("/movies/")) {
            val movie = trpc("movies.getBySlug", mapOf("slug" to slug)) ?: throw ErrorLoadingException("الفيلم غير موجود")
            return newMovieLoadResponse(titleOf(movie) ?: slug, "$mainUrl/movies/$slug", TvType.AnimeMovie, "movie:$slug") {
                posterUrl = text(movie, "image")
                backgroundPosterUrl = text(movie, "bannerImage")
                plot = text(movie, "description")
                year = movie.path("year").asInt(0).takeIf { it > 0 }
                duration = movie.path("duration").asInt(0).takeIf { it > 0 }
            }
        }
        val series = trpc("series.getBySlug", mapOf("slug" to slug)) ?: throw ErrorLoadingException("المسلسل غير موجود")
        val id = series.path("id").asLong(0)
        val now = System.currentTimeMillis()
        val list = trpc("episodes.listBySeries", mapOf("seriesId" to id))?.toList().orEmpty()
            .filter { !stillExclusive(it, now) }
            .sortedBy { it.path("sortOrder").asInt(0) }
        val episodes = list.mapNotNull { e ->
            val number = text(e, "episodeNumber") ?: return@mapNotNull null
            newEpisode("ep:$id:$number") {
                episode = number.toIntOrNull()
                val extra = text(e, "title")
                name = if (extra == null) "الحلقة $number" else "الحلقة $number $extra"
                posterUrl = text(e, "thumbnail")
            }
        }
        return newAnimeLoadResponse(titleOf(series) ?: slug, "$mainUrl/series/$slug", TvType.Anime) {
            posterUrl = text(series, "image")
            backgroundPosterUrl = text(series, "bannerImage")
            plot = text(series, "description")
            year = series.path("year").asInt(0).takeIf { it > 0 }
            showStatus = if (series.path("status").asText() == "completed") ShowStatus.Completed else ShowStatus.Ongoing
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    /** Whether an episode is still exclusive to VIP members (vipExclusive for vipExclusiveDays after publishedAt). */
    private fun stillExclusive(e: JsonNode, now: Long): Boolean {
        if (e.path("isStillExclusive").asBoolean(false)) return true
        if (!e.path("vipExclusive").asBoolean(false)) return false
        val days = e.path("vipExclusiveDays").asInt(0)
        val published = text(e, "publishedAt") ?: text(e, "createdAt") ?: return true
        if (days <= 0) return true
        val start = runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(published.take(19))?.time
        }.getOrNull() ?: return true
        return now < start + days * 86_400_000L
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // newEpisode()/newMovieLoadResponse() turn their data into an address on the site (fixUrl): the key is its last part.
        val data = data.substringAfterLast('/')
        val isMovie = data.startsWith("movie:")
        val item = if (isMovie) {
            trpc("movies.getBySlug", mapOf("slug" to data.removePrefix("movie:")))
        } else {
            val parts = data.removePrefix("ep:").split(':', limit = 2)
            val id = parts.getOrNull(0)?.toLongOrNull() ?: return false
            trpc("episodes.getByNumber", mapOf("seriesId" to id, "episodeNumber" to (parts.getOrNull(1) ?: return false)))
        } ?: return false
        if (!isMovie && stillExclusive(item, System.currentTimeMillis())) return false
        // Servers the site has paused, or keeps for VIP members, are not offered (as on the site for free visitors).
        val closed = trpc("serverControl.getPaused", mapOf("contentType" to if (isMovie) "movies" else "series"))
            ?.filter { it.path("isPaused").asBoolean(false) || it.path("vipOnly").asBoolean(false) }
            ?.map { it.path("serverKey").asText() }?.toSet().orEmpty()
        var found = false
        val servers = listOf(
            Triple("server1", "videoUrl", "سيرفر 1 (Softsub)"),
            Triple("server2", "videoUrl2", "سيرفر 2 (Hardsub)"),
            Triple("server3", "videoUrl3", "سيرفر 3"),
            Triple("byse", "filemoonUrl", "Byse"),
            Triple("earnvids", "earnvidsUrl", "Earnvids"),
        )
        for ((key, field, label) in servers) {
            if (key in closed) continue
            val url = text(item, field)?.takeIf { it.startsWith("http") } ?: continue
            val quality = when (field) {
                "videoUrl" -> qualityOf(text(item, "softsubQuality"))
                "videoUrl2", "videoUrl3" -> qualityOf(text(item, "hardsubQuality"))
                else -> Qualities.Unknown.value
            }
            val drive = Regex("""drive\.google\.com/file/d/([\w-]+)""").find(url)?.groupValues?.get(1)
                ?: Regex("""drive\.google\.com/.*[?&]id=([\w-]+)""").find(url)?.groupValues?.get(1)
            when {
                drive != null -> {
                    callback(newExtractorLink(name, "$name · $label", "https://drive.usercontent.google.com/download?id=$drive&export=download&confirm=t", ExtractorLinkType.VIDEO) {
                        this.quality = quality
                    })
                    found = true
                }
                url.contains("gofile.io/download/") || Regex("""\.(mkv|mp4|webm)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> {
                    callback(newExtractorLink(name, "$name · $label", url, if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                        this.quality = quality
                    })
                    found = true
                }
                else -> if (loadExtractor(url, "$mainUrl/", subtitleCallback, callback)) found = true
            }
        }
        if (!isMovie) {
            item.path("id").asLong(0).takeIf { it > 0 }?.let { eid ->
                trpc("subtitles.listByEpisode", mapOf("episodeId" to eid))?.forEach { s ->
                    val u = text(s, "url") ?: text(s, "fileUrl") ?: return@forEach
                    subtitleCallback(newSubtitleFile(text(s, "language") ?: text(s, "label") ?: "العربية", u))
                }
            }
        }
        return found
    }

    private fun qualityOf(label: String?): Int = when {
        label == null -> Qualities.Unknown.value
        label.contains("4K", true) || label.contains("2160") -> Qualities.P2160.value
        label.contains("1080") -> Qualities.P1080.value
        label.contains("720") -> Qualities.P720.value
        label.contains("480") -> Qualities.P480.value
        else -> Qualities.Unknown.value
    }

    private fun text(node: JsonNode, key: String): String? =
        node.path(key).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() && it != "null" && it != "available" }

    private companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
