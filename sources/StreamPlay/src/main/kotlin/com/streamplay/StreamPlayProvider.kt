package com.streamplay

import com.csasian.shared.CsBrowse
import com.csasian.shared.CsMore
import com.csasian.shared.CsSearch
import com.csasian.shared.CsTmdbBrowse
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A TMDB catalogue (through the keyless proxy our TMDB sources use) whose titles play from all our
 * TMDB sources at once ([Members]). Title URLs are TMDB's own pages, `.../movie/{id}` and
 * `.../tv/{id}`; link data is `.../movie/{id}` or `.../tv/{id}/{season}/{episode}`.
 *
 * Two sources share this: [StreamPlayProvider] (everything) and [StreamPlayAnimeProvider].
 */
abstract class TmdbPlayProvider : MainAPI() {
    override var mainUrl = "https://www.themoviedb.org"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true

    /** Category sections of shared/CsTmdbBrowse.kt this source offers (null = all). */
    protected abstract val sections: Set<String>?

    /** Keeps a search result (a TMDB `search/multi` item); anime keeps only animation. */
    protected open fun keep(item: JsonNode): Boolean = true

    // Category browsing (shared/CsTmdbBrowse.kt), shown as our own cards.
    protected val browse: CsBrowse by lazy {
        CsTmdbBrowse.create(this, name, only = sections, get = { tmdbOrNull(it) }) { results, kind -> toResults(results, kind) }
    }

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: CsMore.wrap(this, request, page, rowPage(page, request))

    // Categories SkyStream Dev shows itself (shared/CsCategories.kt); the engine finds these by name.
    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    /** A home row: [MainPageRequest.data] is a TMDB path, e.g. "discover/tv?with_genres=16". */
    private suspend fun rowPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data
        val kind = when {
            path.startsWith("movie") || path.startsWith("discover/movie") || path.startsWith("trending/movie") -> "movie"
            path.startsWith("tv") || path.startsWith("discover/tv") || path.startsWith("trending/tv") -> "tv"
            else -> null
        }
        val sep = if (path.contains("?")) "&" else "?"
        val json = tmdb("$path${sep}page=$page")
        return newHomePageResponse(request.name, toResults(json["results"], kind), hasNextPage(json, page))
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
            val json = tmdb("search/multi?query=${enc(q.trim())}&page=$p&include_adult=false")
            val kept = json["results"]?.filter { keep(it) }.orEmpty()
            toResults(kept, null) to hasNextPage(json, p)
        }

    // A "分类 Categories" card opens the category page (browse.load first: it checks who is asking).
    override suspend fun load(url: String): LoadResponse =
        browse.load(url) ?: CsMore.load(this, url) ?: loadTitle(url)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data) // ▶ on a category's own page opens the category page again.
        val m = PLAY_REGEX.find(data) ?: return false
        val (type, id, s, e) = m.destructured
        val play = Play(type, id, s.toIntOrNull(), e.toIntOrNull())
        if (play.isTv && (play.season == null || play.episode == null)) return false
        return Members.loadLinks(play, subtitleCallback, callback)
    }

    private suspend fun loadTitle(url: String): LoadResponse {
        val m = TITLE_REGEX.find(url) ?: throw ErrorLoadingException("Invalid StreamPlay URL: $url")
        val type = m.groupValues[1]
        val id = m.groupValues[2]
        val d = tmdb("$type/$id?append_to_response=credits,recommendations,similar,external_ids,videos")
        val title = d.text("title") ?: d.text("name") ?: throw ErrorLoadingException("Title not found")
        val poster = image(d.text("poster_path"), "w500")
        val backdrop = image(d.text("backdrop_path"), "w1280")
        val plotText = d.text("overview")
        val yearValue = (d.text("release_date") ?: d.text("first_air_date"))?.take(4)?.toIntOrNull()
        val scoreValue = d["vote_average"]?.asDouble()?.takeIf { it > 0 }?.let { Score.from10(it) }
        val tagList = d["genres"]?.mapNotNull { it.text("name") }.orEmpty()
        val actorList = d["credits"]?.get("cast")?.take(20)?.mapNotNull { c ->
            val actorName = c.text("name") ?: return@mapNotNull null
            ActorData(Actor(actorName, image(c.text("profile_path"), "w185")), roleString = c.text("character"))
        }.orEmpty()
        val trailer = d["videos"]?.get("results")
            ?.firstOrNull { it.text("site") == "YouTube" && it.text("type") == "Trailer" }
            ?.text("key")?.let { "https://www.youtube.com/watch?v=$it" }
        val recs = (toResults(d["recommendations"]?.get("results"), type) +
            toResults(d["similar"]?.get("results"), type)).distinctBy { it.url }
        val imdb = d.text("imdb_id") ?: d["external_ids"]?.text("imdb_id")
        val showType = typeOf(d, type)

        if (type == "movie") {
            return newMovieLoadResponse(title, url, showType, "$mainUrl/movie/$id") {
                posterUrl = csPoster(poster)
                backgroundPosterUrl = csPoster(backdrop)
                plot = plotText
                year = yearValue
                score = scoreValue
                tags = tagList
                actors = actorList
                duration = d["runtime"]?.asInt()?.takeIf { it > 0 }
                recommendations = recs
                addTMDbId(id)
                addImdbId(imdb)
                addTrailer(trailer)
            }
        }

        val episodes = loadEpisodes(id, d)
        if (episodes.isEmpty()) throw ErrorLoadingException("No aired episodes")
        return newTvSeriesLoadResponse(title, url, showType, episodes) {
            posterUrl = csPoster(poster)
            backgroundPosterUrl = csPoster(backdrop)
            plot = plotText
            year = yearValue
            score = scoreValue
            tags = tagList
            actors = actorList
            duration = d["episode_run_time"]?.firstOrNull()?.asInt()?.takeIf { it > 0 }
            recommendations = recs
            addTMDbId(id)
            addImdbId(imdb)
            addTrailer(trailer)
        }
    }

    /** Every aired episode of every regular season (specials are skipped). */
    private suspend fun loadEpisodes(id: String, show: JsonNode): List<Episode> {
        val seasonNumbers = show["seasons"]?.mapNotNull { it["season_number"]?.asInt() }
            ?.filter { it > 0 }?.distinct()?.sorted().orEmpty()
        val now = today()
        val seasons = seasonNumbers.amap { s -> s to tmdbOrNull("tv/$id/season/$s") }
        return seasons.sortedBy { it.first }.flatMap { (seasonNumber, json) ->
            json?.get("episodes")?.mapNotNull { ep ->
                val number = ep["episode_number"]?.asInt()?.takeIf { it > 0 } ?: return@mapNotNull null
                val airDate = ep.text("air_date")
                if (airDate == null || airDate > now) return@mapNotNull null
                newEpisode("$mainUrl/tv/$id/$seasonNumber/$number") {
                    name = ep.text("name")
                    season = seasonNumber
                    episode = number
                    description = ep.text("overview")
                    posterUrl = csPoster(image(ep.text("still_path"), "w500"))
                    runTime = ep["runtime"]?.asInt()?.takeIf { it > 0 }
                    score = ep["vote_average"]?.asDouble()?.takeIf { it > 0 }?.let { Score.from10(it) }
                    addDate(airDate)
                }
            }.orEmpty()
        }
    }

    /** Anime for Japanese animation, Asian drama for Korean / Chinese / Japanese / Thai shows. */
    private fun typeOf(d: JsonNode, type: String): TvType {
        val genres = d["genres"]?.mapNotNull { it["id"]?.asInt() }.orEmpty()
        val lang = d.text("original_language")
        val countries = (d["origin_country"]?.mapNotNull { it.asText() } ?: d["production_countries"]?.mapNotNull { it.text("iso_3166_1") }).orEmpty()
        val animation = 16 in genres
        return when {
            animation && (lang == "ja" || lang == "zh") -> if (type == "movie") TvType.AnimeMovie else TvType.Anime
            type == "movie" -> TvType.Movie
            !animation && countries.any { it in ASIAN } -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
    }

    private fun toResults(results: Iterable<JsonNode>?, defaultType: String?): List<SearchResponse> {
        if (results == null) return emptyList()
        return results.mapNotNull { item ->
            val type = item.text("media_type") ?: defaultType ?: return@mapNotNull null
            if (type != "movie" && type != "tv") return@mapNotNull null
            if (item["adult"]?.asBoolean() == true) return@mapNotNull null
            val id = item.text("id")?.takeIf { it.all(Char::isDigit) } ?: return@mapNotNull null
            val title = item.text("title") ?: item.text("name") ?: return@mapNotNull null
            val url = "$mainUrl/$type/$id"
            val poster = image(item.text("poster_path"), "w342")
            val yearValue = (item.text("release_date") ?: item.text("first_air_date"))?.take(4)?.toIntOrNull()
            val scoreValue = item["vote_average"]?.asDouble()?.takeIf { it > 0 }?.let { Score.from10(it) }
            if (type == "movie") {
                newMovieSearchResponse(title, url, TvType.Movie) {
                    posterUrl = csPoster(poster)
                    year = yearValue
                    score = scoreValue
                }
            } else {
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    posterUrl = csPoster(poster)
                    year = yearValue
                    score = scoreValue
                }
            }
        }.distinctBy { it.url }
    }

    // Once more after a pause when the TMDB proxy fails or refuses (busy), so a row isn't left empty.
    private suspend fun tmdbOrNull(pathAndQuery: String): JsonNode? =
        runCatching { CsTmdbBrowse.wecollege(pathAndQuery) }.getOrNull()?.takeIf { it["results"] != null || it["id"] != null }
            ?: run {
                kotlinx.coroutines.delay(800)
                runCatching { CsTmdbBrowse.wecollege(pathAndQuery) }.getOrNull()
            }

    private suspend fun tmdb(pathAndQuery: String): JsonNode =
        tmdbOrNull(pathAndQuery)?.takeIf { it["status_code"] == null || it["success"]?.asBoolean() != false }
            ?: throw ErrorLoadingException("TMDB is not answering, try again")

    private fun hasNextPage(json: JsonNode, page: Int): Boolean = page < minOf(json["total_pages"]?.asInt() ?: 0, 500)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun image(path: String?, size: String): String? =
        path?.let { if (it.startsWith("http")) it else "https://image.tmdb.org/t/p/$size$it" }

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    protected fun JsonNode.text(field: String): String? =
        this[field]?.takeIf { !it.isNull && !it.isContainerNode }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private val TITLE_REGEX = Regex("""/(movie|tv)/(\d+)""")
        private val PLAY_REGEX = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
        private val ASIAN = setOf("KR", "CN", "TW", "HK", "JP", "TH")
    }
}

/** Movies, TV, K-dramas, C-dramas and anime, from all our TMDB sources. */
class StreamPlayProvider : TmdbPlayProvider() {
    override var name = "StreamPlay CS"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime, TvType.AnimeMovie)
    override val sections: Set<String>? = null

    override val mainPage = browse.mainPage(mainPageOf(
        "trending/all/day" to "Trending Today",
        "movie/popular" to "Popular Movies",
        "tv/popular" to "Popular TV Shows",
        "discover/tv?with_origin_country=KR&with_original_language=ko&without_genres=16,10763,10764,10767&sort_by=popularity.desc" to "K-Drama",
        "discover/tv?with_origin_country=CN|TW|HK&with_original_language=zh|cn&without_genres=16,10763,10764,10767&sort_by=popularity.desc" to "C-Drama",
        "discover/tv?with_genres=16&with_original_language=ja&sort_by=popularity.desc" to "Anime",
        "movie/top_rated" to "Top Rated Movies",
        "tv/top_rated" to "Top Rated TV Shows",
        "discover/tv?with_networks=213" to "Netflix",
        "discover/tv?with_networks=1024" to "Prime Video",
        "discover/tv?with_networks=2739" to "Disney+",
        "discover/tv?with_networks=49" to "HBO Max",
        "discover/tv?with_networks=2552" to "Apple TV+",
    ))
}

/** Japanese anime and Chinese animation (donghua), from all our TMDB sources. */
class StreamPlayAnimeProvider : TmdbPlayProvider() {
    override var name = "StreamPlay Anime CS"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)
    override val sections: Set<String>? = setOf("anime")

    override fun keep(item: JsonNode): Boolean =
        item["genre_ids"]?.any { it.asInt() == 16 } == true && item.text("original_language") in setOf("ja", "zh")

    override val mainPage = browse.mainPage(mainPageOf(
        "discover/tv?with_genres=16&with_original_language=ja&sort_by=popularity.desc" to "Popular Anime",
        "discover/tv?with_genres=16&with_original_language=ja&sort_by=first_air_date.desc&vote_count.gte=20" to "New Anime",
        "discover/tv?with_genres=16&with_original_language=ja&sort_by=vote_average.desc&vote_count.gte=500" to "Top Rated Anime",
        "discover/movie?with_genres=16&with_original_language=ja&sort_by=popularity.desc" to "Anime Movies",
        "discover/tv?with_genres=16&with_original_language=zh&sort_by=popularity.desc" to "Donghua",
    ))
}
