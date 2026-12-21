package com.microtv

import com.csasian.shared.CsMore
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.nodes.Document
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * MicroTV (microtv.cv): Hindi short dramas and vertical reels. Each post is the whole drama as one video ("Full
 * Episode"; a few long ones are split into parts, each its own post), so every title is a film here.
 *
 * The catalogue is plain HTML: 50 cards a page (`/?page=N`), search with `/?search=…`. A post's "Download Video"
 * page (link.microtv.cv/download.php?code=…) has mirror buttons, each a form posted to the same page that answers
 * with a redirect to the file: FSL (an open Cloudflare R2 file, seekable), Google Photos and Pixeldrain. Those
 * redirects are what is played; they expire after about 3 hours, so they are asked for when the title is played.
 * The post's own player (framestream.cv) runs a bot check and is not used.
 */
class MicrotvProvider : MainAPI() {
    override var mainUrl = "https://microtv.cv"
    override var name = "MicroTV Shorts"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie)

    override val mainPage = mainPageOf("$mainUrl/" to "Short Dramas & Vertical Reels")

    private val headers = mapOf("User-Agent" to UA)

    private fun cards(doc: Document): List<SearchResponse> = doc.select("div.post-card > a[href*=/post/]").mapNotNull { a ->
        val title = a.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val poster = a.selectFirst("img")?.attr("src")?.takeIf { it.startsWith("http") }
        // The post page has no picture of its own: the card's goes along in the address.
        val link = a.attr("href") + (poster?.let { "#p=" + URLEncoder.encode(it, "UTF-8") } ?: "")
        newMovieSearchResponse(title.removeSuffix(" Full Episode"), link, TvType.Movie) { posterUrl = poster }
    }

    private fun hasNext(doc: Document, page: Int) = doc.select("a[href*=page=${page + 1}]").isNotEmpty()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get("$mainUrl/?page=$page", headers = headers).document
        return CsMore.wrap(this, request, page, newHomePageResponse(request.name, cards(doc), hasNext(doc, page)))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): com.lagradost.cloudstream3.SearchResponseList? {
        val doc = app.get("$mainUrl/?search=${URLEncoder.encode(query.trim(), "UTF-8")}&page=$page", headers = headers).document
        return com.lagradost.cloudstream3.newSearchResponseList(cards(doc), hasNext(doc, page))
    }

    override suspend fun load(url: String): LoadResponse? {
        CsMore.load(this, url)?.let { return it }
        val page = url.substringBefore('#')
        val poster = url.substringAfter("#p=", "").takeIf { it.isNotEmpty() }?.let { URLDecoder.decode(it, "UTF-8") }
        val doc = app.get(page, headers = headers).document
        val title = doc.selectFirst("h1")?.text()?.trim()?.removeSuffix(" Full Episode") ?: return null
        val download = doc.selectFirst("a[href*=download.php?code=]")?.attr("href") ?: return null
        return newMovieLoadResponse(title, url, TvType.Movie, download) {
            posterUrl = poster
            plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = coroutineScope {
        val ask = mapOf("Referer" to data, "User-Agent" to UA)
        // Each mirror, asked at once; the first in this list is the main link.
        val found = MIRRORS.map { (label, form) ->
            async {
                runCatching {
                    app.post(data, headers = ask, data = form, allowRedirects = false).headers["location"]
                }.getOrNull()?.takeIf { it.startsWith("http") && !it.contains("microtv.cv") }?.let { label to it }
            }
        }.awaitAll().filterNotNull()
        found.forEach { (label, file) ->
            callback(newExtractorLink(name, "MicroTV · $label", file, ExtractorLinkType.VIDEO) {
                quality = Qualities.Unknown.value
            })
        }
        found.isNotEmpty()
    }

    private companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
        val MIRRORS = listOf(
            "FSL" to mapOf("fast_cloud_r2_download" to "1"),
            "Google" to mapOf("download" to "1"),
            "Pixeldrain" to mapOf("pdlink_download" to "1", "mirror" to "pixeldrain"),
        )
    }
}
