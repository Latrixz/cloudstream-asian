package com.nartodrama

import com.csasian.shared.CsMore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

/**
 * Narto Drama (narto-drama.com): short dramas and mini series gathered from many short-drama apps, with English
 * subtitles and dubs.
 *
 * Lists (search, tag pages, Featured) are plain pages that open without checks; each carries its titles as a
 * schema.org ItemList. A show's episode page opens only after the site's "Checking your browser" step, so it is
 * opened in the app's built-in browser, which passes that step by itself, and a script there reads the episode list
 * the page carries and hands it back by asking for an address on a reserved `.invalid` host that never leaves the
 * device (as in the XGShort source). Nothing about the browser is disguised.
 *
 * Episodes the site keeps on its own server (`direct_play_is_local`) are open MP4 files on cdn.nartodrama-api.online
 * and are played as they are. Shows it streams from other apps carry links that expire within minutes, so those are
 * asked for when the episode is played, the way the site's own player renews them: its refresh address
 * (`https://nartodrama.com/e/rs/detail/watch/<slug>/<n>/refresh-source`) with the page's own context token
 * (`refreshSourceContextToken`, valid for some hours; when it has run out the episode page is read again for a new
 * one). That answers with a fresh `play_url` (MP4 or HLS). Links the site would hand to an outside decryption service
 * (DramaBox `.encrypt.mp4`) or that carry DRM are not offered.
 */
class NartodramaProvider : MainAPI() {
    override var mainUrl = "https://narto-drama.com"
    override var name = "Narto Drama Shorts"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.AsianDrama)

    private val json = ObjectMapper()
    private val headers = mapOf("User-Agent" to UA)

    /** The site's Featured page and tags from its Tags menu, with the site's own words. */
    override val mainPage = mainPageOf(
        "featured" to "Featured",
        "tag/romance" to "#Romance",
        "tag/revenge" to "#Revenge",
        "tag/ceo" to "#CEO",
        "tag/rebirth" to "#Rebirth",
        "tag/hidden-identity" to "#Hidden identity",
        "tag/strong-female-lead" to "#Strong female lead",
        "tag/time-travel" to "#Time travel",
        "tag/werewolf" to "#Werewolf",
        "tag/mafia" to "#Mafia",
        "tag/billionaire" to "#Billionaire",
        "tag/superpowers" to "#Superpowers",
        "tag/family" to "#Family",
        "tag/fantasy" to "#Fantasy",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (items, more) = listPage("$mainUrl/${request.data}?lang=$LANG&page=$page", page)
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, more))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val (items, more) = listPage("$mainUrl/search?q=$q&lang=$LANG&page=$page", page)
        return newSearchResponseList(items, more)
    }

    /** One list page: its titles from the page's schema.org ItemList, and whether a next page is linked. */
    private suspend fun listPage(url: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val html = app.get(url, headers = headers).text
        val items = ArrayList<SearchResponse>()
        Regex("""<script type="application/ld\+json">\s*(\{.*?\})\s*</script>""", RegexOption.DOT_MATCHES_ALL).findAll(html).forEach { m ->
            val root = runCatching { json.readTree(m.groupValues[1]) }.getOrNull() ?: return@forEach
            if (root.path("@type").asText() != "CollectionPage") return@forEach
            root.path("mainEntity").path("itemListElement").forEach { e ->
                val link = e.path("url").asText("").takeIf { it.contains("/detail/watch/") } ?: return@forEach
                val title = e.path("name").asText("").trim().takeIf { it.isNotEmpty() } ?: return@forEach
                val image = e.path("image").asText("").takeIf { it.isNotBlank() }?.let { fixUrl(it) }
                items.add(newTvSeriesSearchResponse(title, link.substringBefore('?'), TvType.AsianDrama) { posterUrl = image })
            }
        }
        val more = html.contains("page=${page + 1}")
        return items.distinctBy { it.url } to (items.isNotEmpty() && more)
    }

    override suspend fun load(url: String): LoadResponse {
        CsMore.load(this, url)?.let { return it }
        val slug = url.substringAfter("/detail/watch/").substringBefore('?').substringBefore('/').trim()
        if (slug.isEmpty()) throw ErrorLoadingException("Show not found")
        val info = readShow(slug)
        val title = text(info, "t") ?: throw ErrorLoadingException("Show not found")
        val ctx = text(info, "ctx")
        val pageSlug = text(info, "slug") ?: slug
        val episodes = info.path("eps").mapNotNull { e ->
            val file = text(e, "u")
            val number = e.path("n").asInt(0).takeIf { it > 0 } ?: return@mapNotNull null
            if (file == null && ctx == null) return@mapNotNull null
            val data = json.writeValueAsString(mapOf("u" to file, "h" to e.path("h").asBoolean(false), "s" to text(e, "s"), "slug" to pageSlug, "n" to number, "ctx" to ctx))
            newEpisode(data) {
                episode = number
                name = text(e, "name") ?: "Episode $number"
            }
        }.sortedBy { it.episode ?: 0 }
        val intro = text(info, "intro")
        val plot = if (episodes.isEmpty()) "This show plays only on the Narto Drama website.\n\n${intro.orEmpty()}" else intro
        return newTvSeriesLoadResponse(title, "$mainUrl/detail/watch/$slug", TvType.AsianDrama, episodes) {
            posterUrl = text(info, "poster")?.let { fixUrl(it) }
            this.plot = plot?.trim()
            tags = info.path("tags").mapNotNull { it.asText().removePrefix("#").trim().takeIf { t -> t.isNotEmpty() } }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val e = runCatching { json.readTree(data) }.getOrNull() ?: return false
        text(e, "u")?.let { file ->
            val hls = e.path("h").asBoolean(false) || file.contains(".m3u8")
            callback(newExtractorLink(name, "Narto Drama", file, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                referer = "$mainUrl/"
                quality = Qualities.Unknown.value
            })
            text(e, "s")?.let { subtitleCallback(newSubtitleFile("English", fixUrl(it))) }
            return true
        }
        val slug = text(e, "slug") ?: return false
        val number = e.path("n").asInt(0).takeIf { it > 0 } ?: return false
        val answer = renew(slug, number, text(e, "ctx"))
            ?: renew(slug, number, runCatching { text(readShow(slug), "ctx") }.getOrNull())
            ?: return false
        val file = text(answer, "play_url") ?: return false
        if (file.contains(".encrypt.mp4") || !answer.path("drm").isNull && !answer.path("drm").isMissingNode) return false
        val hls = file.contains(".m3u8") || file.contains("/e/m/") || runCatching {
            app.get(file, headers = headers + mapOf("Range" to "bytes=0-15", "Referer" to "$mainUrl/")).text.startsWith("#EXTM3U")
        }.getOrDefault(false)
        callback(newExtractorLink(name, "Narto Drama", file, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
            referer = "$mainUrl/"
            quality = Qualities.Unknown.value
        })
        val subs = answer.path("multi_subtitles")
        subs.forEach { sub ->
            val u = text(sub, "url") ?: text(sub, "subtitle_url") ?: return@forEach
            subtitleCallback(newSubtitleFile(text(sub, "language_name") ?: text(sub, "name") ?: text(sub, "language") ?: "Subtitle", fixUrl(u)))
        }
        if (subs.size() == 0) text(answer, "subtitle_url")?.let { subtitleCallback(newSubtitleFile("English", fixUrl(it))) }
        return true
    }

    /** A fresh link for episode [number], from the site's refresh address with the page's context token [ctx]. */
    private suspend fun renew(slug: String, number: Int, ctx: String?): JsonNode? {
        if (ctx.isNullOrBlank()) return null
        val url = "$REFRESH/e/rs/detail/watch/$slug/$number/refresh-source?lang=$LANG&rs_ctx=${URLEncoder.encode(ctx, "UTF-8")}&force=1"
        val res = runCatching { app.get(url, headers = headers + mapOf("Origin" to mainUrl, "Referer" to "$mainUrl/")) }.getOrNull() ?: return null
        if (!res.isSuccessful) return null
        return runCatching { json.readTree(res.text) }.getOrNull()?.takeIf { it.path("ok").asBoolean(false) && text(it, "play_url") != null }
    }

    private fun text(node: JsonNode, key: String): String? =
        node.path(key).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    /**
     * Opens episode 1 of [slug] in the app's built-in browser and reads what the page carries: title, intro, tags,
     * poster and its episode list, keeping each episode's own-server file.
     */
    private suspend fun readShow(slug: String): JsonNode {
        val tag = (1..10).map { "abcdefghijklmnopqrstuvwxyz0123456789"[(Math.random() * 36).toInt()] }.joinToString("")
        val chunks = HashMap<Int, String>()
        var total = -1
        val resolver = WebViewResolver(
            interceptUrl = Regex("""^never-matches$"""),
            additionalUrls = listOf(Regex(Regex.escape(SINK_HOST))),
            script = script(tag),
            scriptCallback = { },
            timeout = 45_000L,
        )
        val began = System.currentTimeMillis()
        val failure = runCatching {
            resolver.resolveUsingWebView("$mainUrl/detail/watch/$slug/1?lang=$LANG", "$mainUrl/", emptyMap(), "GET") { request ->
                val url = request.url
                if (url.host == SINK_HOST && url.pathSegments.firstOrNull() == tag) {
                    val index = url.pathSegments.getOrNull(1)?.toIntOrNull()
                    val count = url.pathSegments.getOrNull(2)?.toIntOrNull()
                    val part = url.queryParameter("d")
                    synchronized(chunks) {
                        if (index != null && count != null && part != null) { chunks[index] = part; total = count }
                    }
                }
                synchronized(chunks) { total > 0 && chunks.size >= total }
            }
        }.exceptionOrNull()
        val joined = synchronized(chunks) {
            if (total <= 0 || chunks.size < total) null else (0 until total).joinToString("") { chunks[it].orEmpty() }
        }
        if (joined == null) {
            android.util.Log.w("Nartodrama", "Nartodrama Error-check: $slug: no full answer after ${System.currentTimeMillis() - began} ms; " +
                "chunks ${chunks.size}/$total, failure ${failure?.let { it.javaClass.name + ": " + it.message?.take(200) }}")
            throw ErrorLoadingException("Narto Drama didn't open in the built-in browser; try again")
        }
        val root = runCatching { json.readTree(joined) }.getOrNull() ?: throw ErrorLoadingException("Narto Drama's page couldn't be read")
        text(root, "err")?.let { throw ErrorLoadingException("Narto Drama's page couldn't be read ($it)") }
        return root
    }

    private fun script(tag: String): String = """
(function(){
 if(window.__cs_$tag)return 'running';
 var src=null,ss=document.scripts;for(var i=0;i<ss.length;i++){if(ss[i].textContent.indexOf('const episodeItemsRaw = ')>=0){src=ss[i].textContent;break}}
 if(!src||document.readyState==='loading')return 'waiting';
 window.__cs_$tag=1;
 var out;
 try{
  var m=src.match(/const episodeItemsRaw = (\[[\s\S]*?\]);\n/),items=m?JSON.parse(m[1]):[];
  function q(s){var e=document.querySelector(s);return e?e.textContent.trim():null}
  function c(k){var r=src.match(new RegExp('const '+k+' = "((?:[^"\\\\]|\\\\.)*)"'));try{return r?JSON.parse('"'+r[1]+'"'):null}catch(e){return null}}
  var tags=[].map.call(document.querySelectorAll('a.desktop-tag'),function(a){return a.textContent.trim()});
  var eps=items.map(function(e){var local=e.direct_play_is_local===true&&e.direct_play_url;
   return {n:e.number||e.route_episode_number||0,name:e.title||null,u:local?e.direct_play_url:null,h:!!e.direct_play_is_hls,s:local?(e.direct_subtitle_url||e.subtitle_url||null):null}});
  var base=c('refreshSourceBaseUrl')||'',sm=base.match(/\/detail\/watch\/([^?\/]+)/);
  out={ctx:c('refreshSourceContextToken'),slug:sm?sm[1]:null,t:q('h1.desktop-title')||c('movieTitle'),intro:q('.desktop-intro')||q('.info-intro'),tags:tags,poster:c('movieShareImageUrl')||c('moviePosterUrl'),app:c('movieSourceAppName'),total:items.length,eps:eps};
 }catch(e){out={err:String(e).slice(0,200)}}
 var s=JSON.stringify(out),size=$CHUNK,n=Math.max(1,Math.ceil(s.length/size));
 for(var i=0;i<n;i++){var u='https://$SINK_HOST/$tag/'+i+'/'+n+'?d='+encodeURIComponent(s.substr(i*size,size));new Image().src=u;try{fetch(u,{mode:'no-cors'}).catch(function(){})}catch(e){}}
 return 'sent'})()
""".trimIndent().replace("\n", "")

    private companion object {
        const val LANG = "en-US"
        const val REFRESH = "https://nartodrama.com"
        const val SINK_HOST = "narto-answer.invalid"
        const val CHUNK = 12000
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
