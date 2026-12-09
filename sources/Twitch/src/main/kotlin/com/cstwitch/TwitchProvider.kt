package com.cstwitch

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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

/**
 * Twitch (twitch.tv), live esports and gaming in English. Everything comes from the GraphQL endpoint the site's own
 * pages use (gql.twitch.tv, with the web player's public client id; no sign-in):
 *  - a game's live streams: game(name){ streams(first: 100, options:{languages:["en"]}) }, most watched first
 *    (Twitch refuses cursor paging without its integrity check, so a row pages through those 100);
 *  - tournament channels: users(logins){ stream } (live ones first);
 *  - search: searchCategories (a game's live streams) and searchUsers (channels);
 *  - a channel: user(login){ stream, videos(sort:TIME) } (its past broadcasts, highlights and uploads);
 *  - playing: streamPlaybackAccessToken / videoPlaybackAccessToken, then the HLS playlist from usher.ttvnw.net
 *    (/api/channel/hls/{login}.m3u8 or /vod/{id}.m3u8) with that token. Twitch's own ads stay in the stream.
 *
 * Title URLs are https://www.twitch.tv/{login}; link data is that address (live) or https://www.twitch.tv/videos/{id}.
 */
class TwitchProvider : MainAPI() {
    override var mainUrl = "https://www.twitch.tv"
    override var name = "Twitch"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Live, TvType.TvSeries)

    private val mapper = ObjectMapper()

    override val mainPage = mainPageOf(
        ESPORTS to "Esports live",
        "game:Counter-Strike" to "Counter-Strike",
        "game:Dota 2" to "Dota 2",
        "game:VALORANT" to "VALORANT",
        "game:League of Legends" to "League of Legends",
        "game:Mobile Legends: Bang Bang" to "Mobile Legends",
        "game:PUBG Mobile" to "PUBG Mobile",
    )

    // ---------------------------------------------------------------- GraphQL

    private suspend fun gql(query: String, variables: Map<String, Any?> = emptyMap()): JsonNode {
        val body = mapper.writeValueAsString(mapOf("query" to query, "variables" to variables))
        val res = app.post(
            GQL, headers = mapOf("Client-ID" to CLIENT_ID, "User-Agent" to USER_AGENT),
            requestBody = body.toRequestBody("application/json".toMediaType()), timeout = 20L,
        )
        val root = mapper.readTree(res.text)
        root.path("errors").takeIf { it.isArray && it.size() > 0 }?.let {
            throw ErrorLoadingException("Twitch: ${it[0].path("message").asText()}")
        }
        return root.path("data")
    }

    // ---------------------------------------------------------------- lists

    /**
     * A game's top English live streams, fetched at once and kept a minute so its pages agree: Twitch refuses
     * cursor paging to clients without its integrity check, but gives up to [MOST] streams in one answer.
     */
    private val games = HashMap<String, Pair<Long, List<SearchResponse>>>()

    private suspend fun gameStreams(game: String): List<SearchResponse> {
        synchronized(games) { games[game]?.takeIf { System.currentTimeMillis() - it.first < 60_000 }?.let { return it.second } }
        val edges = gql(GAME_STREAMS, mapOf("name" to game, "first" to MOST)).path("game").path("streams").path("edges")
        val cards = edges.mapNotNull { streamCard(it.path("node")) }.distinctBy { it.url }
        synchronized(games) { games[game] = System.currentTimeMillis() to cards }
        return cards
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == ESPORTS) {
            val cards = if (page == 1) esports() else emptyList()
            return newHomePageResponse(HomePageList(request.name, cards), false)
        }
        val all = gameStreams(request.data.removePrefix("game:"))
        val items = all.drop((page - 1) * ROW).take(ROW)
        return newHomePageResponse(request.name, items, all.size > page * ROW)
    }

    /** The tournament channels: live ones first, most watched first; then the others (their past broadcasts). */
    private suspend fun esports(): List<SearchResponse> {
        val users = gql(USERS, mapOf("logins" to ESPORTS_CHANNELS)).path("users").filter { !it.isNull }
        val live = users.filter { !it.path("stream").isNull && it.path("stream").isObject }
            .sortedByDescending { it.path("stream").path("viewersCount").asInt() }
        val off = users.filter { it !in live }
        return live.mapNotNull { u -> streamCard(u.path("stream").also { (it as? com.fasterxml.jackson.databind.node.ObjectNode)?.set<JsonNode>("broadcaster", u) }) } +
            off.map { channelCard(it) }
    }

    /** A live stream: who, and what they're streaming; its picture is the stream's own preview. */
    private fun streamCard(s: JsonNode): SearchResponse? {
        val user = s.path("broadcaster")
        val login = user.path("login").asText().ifBlank { return null }
        val who = user.path("displayName").asText().ifBlank { login }
        val title = s.path("title").asText().trim()
        return newLiveSearchResponse(if (title.isBlank()) who else "$who · ${title.take(70)}", "$mainUrl/$login", TvType.Live) {
            posterUrl = csPoster(s.path("previewImageURL").asText().ifBlank { null } ?: user.path("profileImageURL").asText().ifBlank { null })
        }
    }

    /** An offline channel: opens its past broadcasts. */
    private fun channelCard(u: JsonNode): SearchResponse {
        val login = u.path("login").asText()
        return newTvSeriesSearchResponse(u.path("displayName").asText().ifBlank { login }, "$mainUrl/$login", TvType.TvSeries) {
            posterUrl = csPoster(u.path("profileImageURL").asText().ifBlank { null })
        }
    }

    // ---------------------------------------------------------------- search

    /** Games that match (their English live streams, most watched first) and channels that match (live ones first). */
    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val q = query.trim().ifEmpty { return@coroutineScope emptyList() }
        val games = async {
            runCatching {
                gql(SEARCH_GAMES, mapOf("q" to q)).path("searchCategories").path("edges")
                    .map { it.path("node") }.filter { it.path("viewersCount").asInt() > 0 }.take(2)
                    .map { g -> async { runCatching { gameStreams(g.path("name").asText()).take(SEARCH_STREAMS) }.getOrDefault(emptyList()) } }
                    .awaitAll().flatten()
            }.getOrDefault(emptyList())
        }
        // Channels streaming in English right now (search's channels aren't filtered by language).
        val englishLive = HashSet<String>()
        val channels = async {
            runCatching {
                gql(SEARCH_USERS, mapOf("q" to q)).path("searchUsers").path("edges").map { it.path("node") }
                    .sortedByDescending { it.path("stream").path("viewersCount").asInt(-1) }
                    .mapNotNull { u ->
                        if (u.path("stream").path("language").asText().equals("EN", true)) synchronized(englishLive) { englishLive += "$mainUrl/${u.path("login").asText()}" }
                        if (u.path("stream").isObject) streamCard(u.path("stream").also { (it as com.fasterxml.jackson.databind.node.ObjectNode).set<JsonNode>("broadcaster", u) })
                        else channelCard(u)
                    }
            }.getOrDefault(emptyList())
        }
        val (live, off) = channels.await().partition { it.type == TvType.Live }
        val (english, other) = live.partition { it.url in englishLive }
        (english + games.await() + other + off).distinctBy { it.url }
    }

    // ---------------------------------------------------------------- a channel

    override suspend fun load(url: String): LoadResponse {
        val login = url.trimEnd('/').substringAfterLast('/').substringBefore('?').lowercase()
        val u = gql(CHANNEL, mapOf("login" to login)).path("user")
        if (u.isMissingNode || u.isNull) throw ErrorLoadingException("No Twitch channel $login")
        val who = u.path("displayName").asText().ifBlank { login }
        val about = u.path("description").asText().trim().ifBlank { null }
        val stream = u.path("stream")
        if (stream.isObject) {
            val game = stream.path("game").path("displayName").asText().ifBlank { null }
            val viewers = stream.path("viewersCount").asInt()
            return newLiveStreamLoadResponse(who, url, "$mainUrl/$login") {
                posterUrl = csPoster(stream.path("previewImageURL").asText().ifBlank { null })
                backgroundPosterUrl = csPoster(u.path("bannerImageURL").asText().ifBlank { null } ?: stream.path("previewImageURL").asText())
                plot = listOfNotNull(
                    stream.path("title").asText().trim().ifBlank { null },
                    listOfNotNull(game, "$viewers watching").joinToString(" · "),
                    about,
                ).joinToString("\n\n")
                tags = listOfNotNull(game, "Live")
            }
        }
        // Offline: its videos, newest first (past broadcasts, highlights, uploads).
        val episodes = u.path("videos").path("edges").map { it.path("node") }.mapIndexed { i, v ->
            val minutes = v.path("lengthSeconds").asInt() / 60
            newEpisode("$mainUrl/videos/${v.path("id").asText()}") {
                name = v.path("title").asText().trim().ifBlank { "Broadcast" }
                posterUrl = v.path("previewThumbnailURL").asText().takeIf { "404_processing" !in it && it.isNotBlank() }
                description = listOfNotNull(v.path("createdAt").asText().take(10).ifBlank { null }, if (minutes > 0) "$minutes min" else null).joinToString(" · ")
                episode = i + 1
                runTime = minutes
            }
        }
        if (episodes.isEmpty()) throw ErrorLoadingException("$who is offline and has no past broadcasts")
        return newTvSeriesLoadResponse(who, url, TvType.TvSeries, episodes) {
            posterUrl = csPoster(u.path("profileImageURL").asText().ifBlank { null })
            backgroundPosterUrl = csPoster(u.path("bannerImageURL").asText().ifBlank { null })
            plot = listOfNotNull("Offline now: its past broadcasts.", about).joinToString("\n\n")
        }
    }

    // ---------------------------------------------------------------- playing

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // A past broadcast is …/videos/{id}; anything else is a channel, …/{login}, played live.
        val live = "/videos/" !in data
        val id = data.trimEnd('/').substringAfterLast('/').substringBefore('?')
        val token = if (live) gql(LIVE_TOKEN, mapOf("login" to id)).path("streamPlaybackAccessToken")
        else gql(VOD_TOKEN, mapOf("id" to id)).path("videoPlaybackAccessToken")
        val value = token.path("value").asText().ifBlank { throw ErrorLoadingException("Twitch gave no playback token") }
        val sig = token.path("signature").asText()
        val query = "sig=$sig&token=${URLEncoder.encode(value, "UTF-8")}&allow_source=true&allow_audio_only=false" +
            "&player=twitchweb&playlist_include_framerate=true&supported_codecs=avc1&p=${(Math.random() * 9_000_000).toInt() + 1_000_000}"
        val playlist = if (live) "$USHER/api/channel/hls/$id.m3u8?$query" else "$USHER/vod/$id.m3u8?$query"
        callback(newExtractorLink(name, if (live) "Twitch live" else "Twitch", playlist, ExtractorLinkType.M3U8) {
            referer = "$mainUrl/"
            headers = mapOf("User-Agent" to USER_AGENT)
        })
        return true
    }

    companion object {
        private const val GQL = "https://gql.twitch.tv/gql"
        private const val USHER = "https://usher.ttvnw.net"
        /** The client id twitch.tv's own web player sends. */
        private const val CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val ESPORTS = "esports"
        private const val ROW = 30
        private const val MOST = 100
        private const val SEARCH_STREAMS = 20

        /** Official tournament channels (English): shown first when live. */
        private val ESPORTS_CHANNELS = listOf(
            "eslcs", "eslcsb", "esl_dota2", "pgl", "pgl_cs2", "pgl_dota2", "blastpremier", "blast", "blastdota",
            "starladder_cs_en", "weplay_esports", "epicenter", "beyondthesummit", "faceit",
            "valorant", "valorant_americas", "valorant_emea", "valorant_pacific",
            "riotgames", "lolesports", "lck", "lec", "mlbb_esports", "pubgmobile",
        )

        private const val STREAM_FIELDS = "title viewersCount previewImageURL(width: 440, height: 248) game { displayName } broadcaster { login displayName profileImageURL(width: 300) }"
        private const val GAME_STREAMS = "query(\$name: String!, \$first: Int) { game(name: \$name) { streams(first: \$first, options: { languages: [\"en\"] }) { edges { node { $STREAM_FIELDS } } } } }"
        private const val USER_FIELDS = "login displayName profileImageURL(width: 300) stream { title viewersCount language previewImageURL(width: 440, height: 248) game { displayName } }"
        private const val USERS = "query(\$logins: [String!]) { users(logins: \$logins) { $USER_FIELDS } }"
        private const val SEARCH_GAMES = "query(\$q: String!) { searchCategories(query: \$q, first: 5) { edges { node { name viewersCount } } } }"
        private const val SEARCH_USERS = "query(\$q: String!) { searchUsers(userQuery: \$q, first: 15) { edges { node { $USER_FIELDS } } } }"
        private const val CHANNEL = "query(\$login: String!) { user(login: \$login) { login displayName description profileImageURL(width: 300) bannerImageURL stream { title viewersCount previewImageURL(width: 1280, height: 720) game { displayName } } videos(first: 40, sort: TIME) { edges { node { id title lengthSeconds createdAt previewThumbnailURL(width: 440, height: 248) } } } } }"
        private const val LIVE_TOKEN = "query(\$login: String!) { streamPlaybackAccessToken(channelName: \$login, params: { platform: \"web\", playerBackend: \"mediaplayer\", playerType: \"site\" }) { value signature } }"
        private const val VOD_TOKEN = "query(\$id: ID!) { videoPlaybackAccessToken(id: \$id, params: { platform: \"web\", playerBackend: \"mediaplayer\", playerType: \"site\" }) { value signature } }"
    }
}
