package com.streamplay

import android.util.Log
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** What to play: a TMDB movie, or an episode of a TMDB show. */
data class Play(val type: String, val id: String, val season: Int?, val episode: Int?) {
    val isTv get() = type == "tv"
}

/**
 * Our TMDB sources, compiled into this plugin (see build.gradle.kts). Each one's link lookup takes
 * the same link data its own episodes carry, which is built from the TMDB id alone, so StreamPlay
 * asks every one of them directly, without loading their details pages.
 */
object Members {
    private const val TAG = "StreamPlay"

    /** Sources asked at once (a TV box shouldn't run all of them together), and each one's limit. */
    private const val AT_ONCE = 5
    private const val PER_SOURCE_MS = 25_000L
    private const val SUBS_PER_LANGUAGE = 3
    /** Apps that wait for every link before playing (SkyStream, StreamLah): after the first link,
     *  the others get this long to join, then the slow ones are left out. */
    private const val AFTER_FIRST_MS = 8_000L

    /** CsBackup's marker for "don't add backups to these links": each member would otherwise
     *  search all our other installed sources for the same title. */
    private const val NO_BACKUPS = "csasian-backup"

    private class Member(val api: MainAPI, val data: (base: String, p: Play) -> String)

    // Best first: CloudStream lists links as they arrive, and the 4K / multi-audio ones lead.
    private val all: List<Member> by lazy {
        listOf(
            Member(com.cinejoy.CinejoyProvider()) { u, p ->
                if (p.isTv) "$u/watch/tv/${p.id}/${p.season}/${p.episode}" else "$u/watch/movie/${p.id}"
            },
            Member(com.zxcstream.ZxcstreamProvider()) { u, p ->
                if (p.isTv) "$u/watch/tv/${p.id}/${p.season}/${p.episode}" else "$u/watch/movie/${p.id}"
            },
            Member(com.rivestream.RivestreamProvider()) { u, p ->
                if (p.isTv) "$u/watch?type=tv&id=${p.id}&season=${p.season}&episode=${p.episode}" else "$u/watch?type=movie&id=${p.id}"
            },
            Member(com.movies321.Movies321Provider()) { u, p ->
                if (p.isTv) "$u/watch/tv/${p.id}?season=${p.season}&episode=${p.episode}" else "$u/watch/movie/${p.id}"
            },
            Member(com.movy.MovyProvider()) { u, p ->
                if (p.isTv) "$u/tv/${p.id}?s=${p.season}&e=${p.episode}" else "$u/movie/${p.id}"
            },
            Member(com.rivo.RivoProvider()) { u, p ->
                if (p.isTv) "$u/watch/tv/${p.id}/${p.season}/${p.episode}" else "$u/watch/movie/${p.id}"
            },
            Member(com.framextv.FramextvProvider()) { u, p ->
                if (p.isTv) "$u/embed/tv/${p.id}/${p.season}/${p.episode}" else "$u/embed/movie/${p.id}"
            },
            Member(com.crackle.CrackleProvider()) { u, p ->
                if (p.isTv) "$u/play/tv/${p.id}/${p.season}/${p.episode}" else "$u/play/movie/${p.id}"
            },
        )
    }

    /** Asks every member for [play]'s links; true when any member found one. */
    suspend fun loadLinks(
        play: Play,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // Eight sources together offer hundreds of subtitle files: keep a few per language.
        val seenSubs = HashSet<String>()
        val perLang = HashMap<String, Int>()
        val subs: (SubtitleFile) -> Unit = { s ->
            val lang = s.lang.trim().lowercase().substringBefore(' ').substringBefore('(').substringBefore('-')
            val keep = synchronized(seenSubs) {
                val n = perLang[lang] ?: 0
                if (n < SUBS_PER_LANGUAGE && seenSubs.add(s.url)) { perLang[lang] = n + 1; true } else false
            }
            if (keep) subtitleCallback(s)
        }
        val found = AtomicInteger(0)
        val firstAt = java.util.concurrent.atomic.AtomicLong(0L)
        val gate = Semaphore(AT_ONCE)
        coroutineScope {
            val jobs = all.map { m ->
                async {
                    gate.withPermit {
                        val data = m.data(m.api.mainUrl.trimEnd('/'), play)
                        val started = System.currentTimeMillis()
                        var count = 0
                        try {
                            withTimeoutOrNull(PER_SOURCE_MS) {
                                withContext(CoroutineName(NO_BACKUPS)) {
                                    m.api.loadLinks(data, false, subs) { link ->
                                        count++
                                        if (found.incrementAndGet() == 1) firstAt.set(System.currentTimeMillis())
                                        callback(link)
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            Log.w(TAG, "${m.api.name}: ${e.javaClass.simpleName}: ${e.message}")
                        }
                        Log.i(TAG, "${m.api.name}: $count links in ${System.currentTimeMillis() - started} ms")
                    }
                }
            }
            // Done when every source has answered, or a while after the first link arrived.
            while (jobs.any { it.isActive }) {
                val first = firstAt.get()
                if (first > 0 && System.currentTimeMillis() - first > AFTER_FIRST_MS) break
                kotlinx.coroutines.delay(200)
            }
            jobs.forEach { it.cancel() }
        }
        return found.get() > 0
    }
}
