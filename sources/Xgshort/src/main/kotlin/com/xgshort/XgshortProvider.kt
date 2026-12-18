package com.xgshort

import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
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
 * 西瓜短剧 (xgshort.com). Its data requests (/api/…) only answer a real browser: Cloudflare refuses the app's own
 * HTTP client, while the video files on its CDN are open. So every data request is made from inside the site's own
 * page in the app's built-in browser, exactly as the page's own code makes it (with the page's guest login), and the
 * answer is handed back by asking for an address on a reserved `.invalid` host that the app watches for and that
 * never leaves the device: as an image (Android sees every request) and as a fetch() (StreamLah's desktop browser
 * only sees fetch/XHR, loaded resources and media; a failed image never shows there). Nothing about the browser is disguised; where the site lets the device's browser in, this
 * works, and where it doesn't, it fails with a message.
 */
class XgshortProvider : MainAPI() {
    override var mainUrl = "https://www.xgshort.com"
    override var name = "西瓜短剧 XGShort"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val json = ObjectMapper()

    private data class Call(val path: String, val method: String = "GET", val body: String? = null)

    /** The site's channels (its menu: 短剧, AI短剧, 电视剧, 电影), by their `channeid`. */
    private val channels = listOf("1" to "短剧", "71" to "AI短剧", "3" to "电视剧", "2" to "电影")

    /**
     * The site's own filter lists (/api/list/getfilterstags), in its order: an option's value is its place in the
     * list, which is the id the site sends. The site's "全部…" (0) is left out (unset means all), as are an empty
     * entry and repeats that differ only by a space.
     */
    private fun options(names: String, newestYearsFirst: Boolean = false): List<CsCategories.Option> {
        val seen = HashSet<String>()
        val all = names.split('|').mapIndexedNotNull { i, label ->
            val clean = label.trim()
            if (i == 0 || clean.isEmpty() || clean == "{" || !seen.add(clean.replace(" ", ""))) null else CsCategories.Option(i.toString(), clean)
        }
        return if (newestYearsFirst) all.sortedByDescending { it.label.toIntOrNull() ?: 0 } else all
    }

    private val filters = listOf(
        CsCategories.Filter("genre", "题材", options(GENRES)),
        CsCategories.Filter("area", "地区", options(AREAS)),
        CsCategories.Filter("lang", "语言", options(LANGUAGES)),
        CsCategories.Filter("year", "年份", options(YEARS, newestYearsFirst = true)),
        CsCategories.Filter("status", "状态", options(STATUSES)),
    )
    private val sorts = listOf(CsCategories.Option("0", "全部"), CsCategories.Option("1", "人气最高"), CsCategories.Option("2", "评分最高"))

    private val browse = CsBrowse(
        this,
        name,
        channels.map { (id, label) -> CsBrowse.Section(id, label, filters, sorts) },
        includeAdultOptions = true,
    ) { id, chosen, query, page ->
        if (query.isNotBlank()) {
            // The site's search covers every channel: keep this one's.
            val (items, more) = searchPage(query, page)
            items.filter { it.second == id }.map { it.first } to more
        } else {
            val ids = listOf(CsCategories.SORT, "genre", "area", "lang", "year", "status").map { chosen[it].orEmpty().ifBlank { "0" } }
            listPage(id, ids, page)
        }
    }

    override val mainPage = browse.mainPage(listOf(MainPageData("推荐", FEED)) + channels.map { (id, label) -> MainPageData(label, id) })

    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        browse.rowPage(request)?.let { return it }
        val (items, hasNext) = if (request.data == FEED) {
            // The site's explore feed: ten videos a request, each episode 1 of a drama. Three requests per app page.
            val answers = api((0 until FEED_PER_PAGE).map { Call("/api/video/recommend?page=${(page - 1) * FEED_PER_PAGE + it + 1}&size=10") })
            val cards = answers.flatMap { list(it) }.mapNotNull { card(it) }.distinctBy { it.url }
            cards to (cards.isNotEmpty() && page < MAX_FEED_PAGES)
        } else {
            listPage(request.data, List(6) { "0" }, page)
        }
        return com.csasian.shared.CsMore.wrap(this, request, page, newHomePageResponse(request.name, items, hasNext = hasNext))
    }

    /**
     * One app page of a channel's list (/api/list/getfiltersdata, what the site's own category pages scroll
     * through): [ids] are the sort, 题材, 地区, 语言, 年份 and 状态 ids, "0" for all. The site pages by 20; an app
     * page is [LIST_PER_PAGE] of those, asked for together.
     */
    private suspend fun listPage(channel: String, ids: List<String>, page: Int): Pair<List<SearchResponse>, Boolean> {
        val first = (page - 1) * LIST_PER_PAGE + 1
        val answers = api((first until first + LIST_PER_PAGE).map {
            Call("/api/list/getfiltersdata?channeid=$channel&ids=${ids.joinToString(",")}&page=$it&size=$SITE_PAGE")
        })
        val items = answers.flatMap { list(it) }.mapNotNull { card(it) }.distinctBy { it.url }
        val last = answers.lastOrNull()
        val more = last?.path("hasMore")?.asBoolean(false) == true ||
            (last != null && last.path("total").asInt(0) > (first + LIST_PER_PAGE - 1) * SITE_PAGE)
        return items to (items.isNotEmpty() && more)
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, more) = searchPage(query, page)
        return newSearchResponseList(items.map { it.first }, more)
    }

    /** One page of the site's search (all channels), each title with its channel id. */
    private suspend fun searchPage(query: String, page: Int): Pair<List<Pair<SearchResponse, String>>, Boolean> {
        if (query.isBlank()) return emptyList<Pair<SearchResponse, String>>() to false
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val data = api(listOf(Call("/api/list/fuzzysearch?keyword=$q&page=$page&size=$SITE_PAGE"))).first()
        val items = list(data).mapNotNull { item ->
            card(item)?.let { it to (text(item, "channeid", "cidMapper") ?: "") }
        }.distinctBy { it.first.url }
        val more = data?.path("hasMore")?.asBoolean(false) == true || (data?.path("total")?.asInt(0) ?: 0) > page * SITE_PAGE
        return items to (items.isNotEmpty() && more)
    }

    override suspend fun load(url: String): LoadResponse {
        browse.load(url)?.let { return it }
        com.csasian.shared.CsMore.load(this, url)?.let { return it }
        val id = url.substringAfter("/detail/").substringAfter("/series/").substringBefore('?').substringBefore('/')
        if (id.isBlank()) throw ErrorLoadingException("找不到这部短剧")
        val data = api(listOf(Call("/api/video/episodes?seriesShortId=$id&page=1&size=5000"))).first()
            ?: throw ErrorLoadingException("西瓜短剧没有回应")
        val info = data.path("seriesInfo")
        val title = text(info, "title", "seriesTitle") ?: throw ErrorLoadingException("找不到这部短剧")
        val episodes = list(data).mapIndexedNotNull { index, ep ->
            val key = text(ep, "episodeAccessKey", "accessKey") ?: return@mapIndexedNotNull null
            newEpisode(key) {
                val number = ep.path("episodeNumber").asInt(0).takeIf { it > 0 } ?: (index + 1)
                episode = number
                name = text(ep, "episodeTitle", "title")?.let { if (it.trim().toIntOrNull() != null) "第${it.trim().toInt()}集" else it } ?: "第${number}集"
                runTime = ep.path("duration").asInt(0).takeIf { it > 0 }?.let { (it + 59) / 60 }
            }
        }
        if (episodes.isEmpty()) throw ErrorLoadingException("这部短剧还没有剧集")
        val type = typeOf(text(info, "contentType", "channeName"))
        val poster = text(info, "coverUrl", "seriesCoverUrl", "cover")
        val plot = text(info, "description", "seriesDescription")
        val tags = info.path("tags").takeIf { it.isArray }?.mapNotNull { it.asText().takeIf { t -> t.isNotBlank() } }
            ?: text(info, "tags")?.split(',')?.map { it.trim() }?.filter { it.isNotBlank() }
        val cast = (text(info, "starring", "actor") ?: "").split(',', '，').map { it.trim() }.filter { it.isNotBlank() }
            .take(20).map { ActorData(Actor(it)) }
        val rating = text(info, "score")?.toDoubleOrNull() ?: data.path("list").path(0).path("seriesScore").asDouble(0.0).takeIf { it > 0 }
        val link = "$mainUrl/detail/$id"
        if (type == TvType.Movie && episodes.size == 1) {
            return newMovieLoadResponse(title, link, TvType.Movie, episodes.first().data) {
                posterUrl = poster
                this.plot = plot
                this.tags = tags
                actors = cast
                duration = episodes.first().runTime
                rating?.let { score = Score.from10(it) }
            }
        }
        return newTvSeriesLoadResponse(title, link, type, episodes) {
            posterUrl = poster
            this.plot = plot
            this.tags = tags
            actors = cast
            showStatus = when (text(info, "updateStatus")) { "已完结" -> ShowStatus.Completed; null -> null; else -> ShowStatus.Ongoing }
            rating?.let { score = Score.from10(it) }
        }
    }

    /** The site's content type (短剧, AI短剧, 电视剧, 电影) as the app's. */
    private fun typeOf(kind: String?): TvType = when (kind) {
        "电影" -> TvType.Movie
        "电视剧" -> TvType.TvSeries
        else -> TvType.AsianDrama
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data)
        // newEpisode() turns its data into an address on the site (fixUrl): the key is its last part.
        val key = data.substringAfterLast('/').substringBefore('?').trim()
        if (key.isBlank()) return false
        val body = json.writeValueAsString(mapOf("type" to "episode", "accessKey" to key))
        val answer = api(listOf(Call("/api/video/url/query", "POST", body))).first() ?: return false
        var found = false
        answer.path("urls").forEach { u ->
            val video = text(u, "cdnUrl", "ossUrl") ?: return@forEach
            val quality = text(u, "quality").orEmpty()
            callback(
                newExtractorLink(name, "西瓜短剧 ${quality.uppercase()}".trim(), video, if (video.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    referer = "$mainUrl/"
                    this.quality = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE).find(quality)?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
                },
            )
            text(u, "subtitleUrl")?.let { subtitleCallback(newSubtitleFile("中文", it)) }
            found = true
        }
        return found
    }

    private fun card(item: JsonNode): SearchResponse? {
        val id = text(item, "seriesShortId", "shortId") ?: return null
        val title = text(item, "seriesTitle", "title")?.takeIf { it.trim().toIntOrNull() == null } ?: return null
        val poster = text(item, "seriesCoverUrl", "coverUrl", "cover", "verticalCover")
        val type = typeOf(text(item, "contentType", "type"))
        if (type == TvType.Movie) return newMovieSearchResponse(title, "$mainUrl/detail/$id", TvType.Movie) { posterUrl = poster }
        return newTvSeriesSearchResponse(title, "$mainUrl/detail/$id", type) { posterUrl = poster }
    }

    private fun list(data: JsonNode?): List<JsonNode> {
        val node = data?.path("list")?.takeIf { it.isArray } ?: data?.takeIf { it.isArray } ?: return emptyList()
        return node.toList()
    }

    private fun text(node: JsonNode, vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
        node.path(k).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotBlank() && it != "null" }
    }

    /**
     * Makes [calls] from inside xgshort.com's own page in the app's built-in browser and gives back each answer's
     * `data` (null where one failed). Throws when the site refuses the device's browser too.
     */
    @Volatile private var lastScript: String? = null

    private suspend fun api(calls: List<Call>): List<JsonNode?> {
        val tag = (1..10).map { "abcdefghijklmnopqrstuvwxyz0123456789"[(Math.random() * 36).toInt()] }.joinToString("")
        val chunks = HashMap<Int, String>()
        var total = -1
        val resolver = WebViewResolver(
            interceptUrl = Regex("""^never-matches$"""),
            additionalUrls = listOf(Regex(Regex.escape(SINK_HOST))),
            script = script(tag, calls),
            scriptCallback = { r -> lastScript = r },
            timeout = 60_000L,
        )
        val began = System.currentTimeMillis()
        var seen = 0
        val failure = runCatching {
            resolver.resolveUsingWebView("$mainUrl/search", "$mainUrl/", emptyMap(), "GET") { request ->
                val url = request.url
                if (url.host == SINK_HOST) seen++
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
        // A line the desktop apps keep in their log (they keep lines naming an Error): what the page gave back.
        if (failure != null || total <= 0 || chunks.size < total) {
            android.util.Log.w("Xgshort", "Xgshort Error-check: ${calls.joinToString { it.path.substringBefore('?') }}: no full answer after " +
                "${System.currentTimeMillis() - began} ms; sink requests $seen, chunks ${chunks.size}/$total, script said ${lastScript?.take(60)}, " +
                "failure ${failure?.let { it.javaClass.name + ": " + it.message?.take(200) }}")
        }
        val joined = synchronized(chunks) {
            if (total <= 0 || chunks.size < total) null else (0 until total).joinToString("") { chunks[it].orEmpty() }
        } ?: throw ErrorLoadingException("西瓜短剧没有在内置浏览器里打开，请稍后再试")
        val answers = runCatching { json.readTree(joined) }.getOrNull()?.toList()
            ?: throw ErrorLoadingException("西瓜短剧的回应无法读取")
        val parsed = answers.map { a ->
            val raw = a.asText()
            val status = raw.substringBefore('|').toIntOrNull() ?: 0
            val body = raw.substringAfter('|', "")
            status to body
        }
        android.util.Log.i("Xgshort", "${calls.joinToString { it.path.substringBefore('?') }}: ${parsed.joinToString { "${it.first}/${it.second.length}" }}")
        if (parsed.isNotEmpty() && parsed.all { it.first == 403 }) {
            throw ErrorLoadingException("西瓜短剧的 Cloudflare 拒绝了这台设备，请稍后再试或换个网络")
        }
        if (parsed.isNotEmpty() && parsed.all { it.first == 0 }) {
            throw ErrorLoadingException("西瓜短剧没有回应，请再试一次")
        }
        return parsed.map { (status, body) ->
            if (status !in 200..299) return@map null
            runCatching { json.readTree(body) }.getOrNull()?.let { root -> root.get("data")?.takeIf { !it.isNull } ?: root }
        }
    }

    private fun script(tag: String, calls: List<Call>): String {
        val list = calls.joinToString(",") { c ->
            "{p:${json.writeValueAsString(c.path)},m:${json.writeValueAsString(c.method)},b:${c.body?.let { json.writeValueAsString(it) } ?: "null"}}"
        }
        // Run once per page (the app runs this script again every moment while it waits). It waits for the page's own
        // guest login and for the page to settle: given a phone's browser name, www.xgshort.com moves itself to
        // m.xgshort.com, and a request started just before that is cancelled by the move (status 0). Those are tried
        // again; on the new page the script starts afresh anyway. After a 401 it waits for the page's own re-login
        // (it renews an expired guest token by itself) and tries once more, then reports.
        return """
(function(){
 if(window.__cs_$tag)return 'running';window.__cs_$tag=1;
 var calls=[$list],tries=0;
 function token(){return localStorage.getItem('Authorization')}
 function one(c,t){var o={method:c.m,credentials:'include',headers:{'Accept':'application/json, text/plain, */*','Content-Type':'application/json'}};
  if(t)o.headers['Authorization']=t;if(c.b)o.body=c.b;
  return fetch(c.p,o).then(function(r){return r.text().then(function(x){return {s:r.status,x:x}})}).catch(function(e){return {s:0,x:String(e)}})}
 function fresh(old,cb){var n=0;(function w(){var t=token();if((t&&t!==old)||n++>40)return cb(t);setTimeout(w,250)})()}
 function report(a){var s=JSON.stringify(a.map(function(r){return r.s+'|'+r.x}));var size=$CHUNK,n=Math.max(1,Math.ceil(s.length/size));
  for(var i=0;i<n;i++){var u='https://$SINK_HOST/$tag/'+i+'/'+n+'?d='+encodeURIComponent(s.substr(i*size,size));new Image().src=u;try{fetch(u,{mode:'no-cors'}).catch(function(){})}catch(e){}}}
 function run(t,again){Promise.all(calls.map(function(c){return one(c,t)})).then(function(a){
  if(!again&&a.some(function(r){return r.s===401})){fresh(t,function(n){run(n,true)});return}
  if(a.some(function(r){return r.s===0})&&(window.__csTry_$tag=(window.__csTry_$tag||0)+1)<4){setTimeout(function(){run(token(),again)},1200);return}
  report(a)})}
 (function wait(){var t=token(),settled=document.readyState==='complete'&&performance.now()>2500;
  if((t&&settled)||tries++>60){setTimeout(function(){run(token(),false)},t?400:0);return}setTimeout(wait,250)})();
 return 'started'})()
""".trimIndent().replace("\n", "")
    }

    private companion object {
        const val SINK_HOST = "xgshort-answer.invalid"
        const val CHUNK = 12000
        const val FEED = "recommend"
        const val FEED_PER_PAGE = 3
        const val MAX_FEED_PAGES = 50
        const val SITE_PAGE = 20
        const val LIST_PER_PAGE = 2

        // The site's filter lists, in its order (an option's place is its id); see options().
        const val GENRES = "全部类型|男频|女频|逆袭|都市|穿越|战神|赘婿|霸总|甜宠|悬疑|奇幻|复仇|家庭|搞笑|重生|乡村|热血|励志|剧情|爱情|罪案|古装|宫廷|动作|青春|武侠|玄幻|喜剧|言情|科幻|警匪|惊悚|商战|偶像|其他|动画|冒险|犯罪|网络电影|同性|恐怖|战争|歌舞|经典|逆 袭|年代|总裁|群像|民国|古风|校园|女强|历险|历史|谍战|反转|现代|豪门|闪婚|马甲|架空|系统|萌宝|亲情|古代|职场|神豪|龙王|直播|异能|皇后|黑道|逼婚|王妃|虐恋|追妻|神医|团宠|太子|江湖|神话|军旅|韩剧|医生|皇子|律师|福宝|御姐|朝堂|仙尊|替嫁|少帅|志怪|女帝|穿书|王爷|校花|帝王|玄学|皇帝|末世|天才|军阀|大叔|病娇|太后|萌宠|荒岛|综艺|锦鲤|远古|公主|异界|婆媳|快穿|厨娘|{|暴富|影后|海岛|世子|嫔妃|将军|后妈|腹黑|盗墓|替身|特工|校草|方言|黑客|逃婚|书生|甜妹|作精|争霸|年下|医疗|未来|主播|痞少|法医|丧尸|戏精|国产剧|港台剧|修真|脑洞|错爱|神童|运动|纪录片|音乐|传记|脱口秀|短片|灾难|毒舌|情色|恋爱|电视剧|校霸|战斗|种田|求生|英剧|家族|诡秘|高冷|成长|赌石|后宫|空间|宠妻|亲人|年上|男强|虐渣|3D|学神|福星|修仙|换嫁|世家|赌场|傲娇|学生|美食|2D|鉴宝|剑客|商界|神女|侠客|萌系|日常|玩梗|恋人|废柴|失忆|征战|魔幻|废土|公路|报恩|御兽|治愈|乱世|龙族|神怪|追夫|异族|极寒|知青|机甲|秘境|星际|银发|厨师|武修|迪化|毒士"
        const val AREAS = "全部地区|大陆|香港|台湾|日本|韩国|美国|新加坡|泰国|印度|欧美|其它|港台|英国|加拿大,其他|英国,其他|土耳其,其他|阿根廷,其他|澳大利亚,其他|巴西,其他|西班牙,其他|丹麦,其他|法国,其他|日韩"
        const val LANGUAGES = "全部语言|国语|粤语|英语|韩语|马来语|泰语|日语|意大利|德语|其它|泰国语|法语|西班牙|国+粤|西班牙语|汉语普通话,国语|土耳其语|普通话|印地语,泰米尔语,泰卢固语|印地语|葡萄牙语|英语,日语|丹麦语|意大利语"
        const val YEARS = "全部年份|2025|2024|2023|2022|2021|2020|2019|2018|2017|2016|2015|更早年份|2014|2026|2027"
        const val STATUSES = "全部状态|已完结|连载中|预告中| 已完结"
    }
}
