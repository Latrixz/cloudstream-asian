package com.idlix

import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * IDLIX's own page, shown to the person, for one play. Its Play button is pressed for them (that only
 * starts the page's player); its countdown, its ads and its robot check are the page's own, and the
 * person deals with the check: this never answers it. The page's requests are watched: the first video
 * playlist or file that isn't an ad is what the page plays, and it is handed to CloudStream with the
 * subtitle files the page loaded. Ads that try to open other sites are stopped.
 */
object PlayWindow {
    class Got(val video: String, val hls: Boolean, val headers: Map<String, String>, val subtitles: List<Pair<String, String>>, val quality: String = "")

    private const val WAIT_MS = 4 * 60_000L

    /** Hosts of the page's ads and trackers: never the film. */
    private val NOT_THE_FILM = listOf(
        "asia9sports", "cutt.ly", "googleusercontent", "doubleclick", "google-analytics", "googletagmanager",
        "googlesyndication", "xyzchat", "cloudflareinsights", "challenges.cloudflare.com", "youtube",
    )

    suspend fun watch(pageUrl: String): Got? = withTimeoutOrNull(WAIT_MS) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val activity = CommonActivity.activity
                if (activity == null) { cont.resume(null); return@suspendCancellableCoroutine }
                val subtitles = LinkedHashMap<String, String>()
                var done = false
                lateinit var dialog: Dialog
                lateinit var web: WebView
                fun finish(got: Got?, why: String) {
                    android.util.Log.i("IdlixPlay", "finish: $why -> ${got?.video}")
                    if (done) return
                    done = true
                    Handler(Looper.getMainLooper()).post {
                        runCatching { web.stopLoading(); web.loadUrl("about:blank"); web.destroy() }
                        runCatching { dialog.dismiss() }
                        if (cont.isActive) cont.resume(got)
                    }
                }

                dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
                val density = activity.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).toInt()

                val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
                val bar = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(10), dp(12), dp(10))
                    setBackgroundColor(Color.parseColor("#1A1546"))
                }
                bar.addView(TextView(activity).apply {
                    text = "IDLIX: wait for its countdown and ad. If it asks, tick \"Verify you are human\". The film then opens in CloudStream by itself."
                    setTextColor(Color.WHITE)
                    textSize = 14f
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                bar.addView(TextView(activity).apply {
                    text = "Close"
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    textSize = 15f
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    isFocusable = true
                    isClickable = true
                    setOnClickListener { finish(null, "Close pressed") }
                })
                root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                web = WebView(activity)
                @SuppressLint("SetJavaScriptEnabled")
                web.settings.javaScriptEnabled = true
                web.settings.domStorageEnabled = true
                web.settings.mediaPlaybackRequiresUserGesture = false
                web.settings.setSupportMultipleWindows(false) // ads' new windows go nowhere
                web.settings.javaScriptCanOpenWindowsAutomatically = false
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
                val site = android.net.Uri.parse(pageUrl).host.orEmpty()
                // Read here, on the main thread: WebView methods may not be called from where requests are seen.
                val agent = web.settings.userAgentString

                web.webViewClient = object : WebViewClient() {
                    // Stay on IDLIX: an ad tapped by mistake doesn't take the page away.
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        request.url.host?.let { it != site && !it.endsWith("cloudflare.com") } == true

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        // Runs on a WebView background thread: anything going wrong here must not take the app down.
                        try { see(request) } catch (e: Throwable) { android.util.Log.w("IdlixPlay", "watch: $e") }
                        return null
                    }

                    private fun see(request: WebResourceRequest) {
                        val url = request.url.toString()
                        val path = request.url.path.orEmpty().lowercase()
                        val host = request.url.host.orEmpty()
                        if (NOT_THE_FILM.any { it in host }) return
                        when {
                            path.endsWith(".vtt") || path.endsWith(".srt") ->
                                subtitles.putIfAbsentCompat(url, label(url))
                            // IDLIX's player service names its HLS master playlist ".../config-{n}.json".
                            path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".mkv") || PLAYER_PLAYLIST.containsMatchIn(path) -> {
                                val headers = LinkedHashMap<String, String>()
                                request.requestHeaders?.forEach { (k, v) -> if (k.lowercase() in KEEP) headers[k] = v }
                                if (headers.keys.none { it.equals("referer", true) }) headers["Referer"] = "https://$site/"
                                headers["User-Agent"] = agent
                                // Subtitles usually come with or just after the playlist: a moment for them.
                                Handler(Looper.getMainLooper()).postDelayed({
                                    finish(Got(url, !path.endsWith(".mp4") && !path.endsWith(".mkv"), headers, subtitles.entries.map { it.value to it.key }), "video")
                                }, 2500)
                            }
                        }
                    }

                    // The page's own Play button, pressed for the person; everything after it is the page's.
                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript(
                            "setTimeout(function(){var b=document.querySelector('button[aria-label=\"Play\"]');if(b)b.click();},1500);",
                            null,
                        )
                    }
                }
                root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                dialog.setContentView(root)
                dialog.setOnDismissListener { finish(null, "dismissed") }
                cont.invokeOnCancellation { finish(null, "cancelled") }
                dialog.show()
                web.loadUrl(pageUrl, mapOf("Referer" to "https://$site/"))
            }
        }
    }

    /** The player service's master playlist: /v/{video}/config-{n}.json (served as application/vnd.apple.mpegurl). */
    private val PLAYER_PLAYLIST = Regex("""/v/(?:[^/]+/)+config-\d+\.json$""")

    private val KEEP = setOf("referer", "origin", "cookie", "authorization")

    /** Only in CloudStream itself: other apps that run CloudStream sources show their windows their own way. */
    fun canShow(): Boolean = try {
        CommonActivity.activity != null &&
            com.lagradost.cloudstream3.CloudStreamApp.context?.packageName.orEmpty().contains("cloudstream", true)
    } catch (_: Throwable) {
        false
    }

    fun label(url: String): String {
        val u = url.lowercase()
        return when {
            "indo" in u || "/i18n/id/" in u || Regex("""[._/-](id|ind)[._/-]""").containsMatchIn(u) -> "Indonesian"
            "eng" in u || "/i18n/en/" in u || Regex("""[._/-]en[._/-]""").containsMatchIn(u) -> "English"
            else -> "Indonesian"
        }
    }

    // Map.putIfAbsent isn't on Android 6.
    private fun <K, V> MutableMap<K, V>.putIfAbsentCompat(k: K, v: V) { if (!containsKey(k)) put(k, v) }

}
