package com.csasian.shared

import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/**
 * A picture's address, for the device it is shown on.
 *
 * Android before 7.1 doesn't trust the certificates many picture servers use now (TMDB's among them), and
 * CloudStream's image loader goes by the device's own list: about half of all posters stayed blank. There,
 * pictures from such a server come through wsrv.nl, an image relay whose certificate those devices trust.
 * Newer devices get the address as it is.
 */
fun csPoster(url: String?): String? = CsPoster.of(url)

internal object CsPoster {
    private const val RELAY = "https://wsrv.nl/?w=800&url="
    private const val PROBE_MS = 3_000

    // 0 on SkyStream's desktop engine.
    private val old: Boolean by lazy { runCatching { android.os.Build.VERSION.SDK_INT in 1..24 }.getOrDefault(false) }
    private val trusted = ConcurrentHashMap<String, Boolean>()

    fun of(url: String?): String? {
        if (url == null || !old || !url.startsWith("https://")) return url
        val host = url.removePrefix("https://").substringBefore('/').substringBefore('?')
        if (host.isEmpty() || host == "wsrv.nl" || trusts(host)) return url
        return RELAY + URLEncoder.encode("ssl:" + url.removePrefix("https://"), "UTF-8")
    }

    /** Whether the device accepts [host]'s certificate; only a certificate it refuses counts against it. */
    private fun trusts(host: String): Boolean {
        trusted[host]?.let { return it }
        val answer = try {
            val conn = URL("https://$host/").openConnection() as HttpsURLConnection
            try {
                conn.connectTimeout = PROBE_MS
                conn.readTimeout = PROBE_MS
                conn.instanceFollowRedirects = false
                conn.connect()
            } finally {
                conn.disconnect()
            }
            true
        } catch (_: SSLException) {
            false
        } catch (_: java.io.IOException) {
            true
        } catch (_: Throwable) {
            return true // Not a moment it can ask: again next time.
        }
        trusted[host] = answer
        return answer
    }
}
