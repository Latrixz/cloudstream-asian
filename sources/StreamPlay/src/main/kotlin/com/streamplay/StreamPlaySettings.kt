package com.streamplay

import android.content.Context
import android.content.SharedPreferences

/**
 * What the person chose in StreamPlay's settings, and how each source has done, kept on the device.
 * Without a place to keep them (an app that gives plugins none) everything is at its default.
 */
object StreamPlaySettings {
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = try {
            context.applicationContext?.getSharedPreferences("streamplay_cs", Context.MODE_PRIVATE)
                ?: context.getSharedPreferences("streamplay_cs", Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
    }

    // Defaults and the ranges offered.
    // All sources at once by default: a slow one (321Movies, Movy, frameXTV take up to 25 s) held a slot
    // the fast ones (1-3 s) waited for. Apps that wait for every link stop 5 s after the first.
    const val AT_ONCE = 8
    const val PER_SOURCE_S = 25
    const val AFTER_FIRST_S = 5
    const val SUBS_PER_LANGUAGE = 3
    val AT_ONCE_RANGE = 1..8
    val PER_SOURCE_RANGE = 5..60
    val AFTER_FIRST_RANGE = 2..30
    val SUBS_RANGE = 0..10

    private fun int(key: String, def: Int, range: IntRange) =
        (try { prefs?.getInt(key, def) } catch (_: Throwable) { null } ?: def).coerceIn(range)

    private fun put(block: SharedPreferences.Editor.() -> Unit) {
        try { prefs?.edit()?.apply { block() }?.apply() } catch (_: Throwable) {}
    }

    var atOnce: Int
        get() = int("atOnce", AT_ONCE, AT_ONCE_RANGE)
        set(v) = put { putInt("atOnce", v) }
    var perSourceSeconds: Int
        get() = int("perSource", PER_SOURCE_S, PER_SOURCE_RANGE)
        set(v) = put { putInt("perSource", v) }
    var afterFirstSeconds: Int
        get() = int("afterFirst", AFTER_FIRST_S, AFTER_FIRST_RANGE)
        set(v) = put { putInt("afterFirst", v) }
    var subsPerLanguage: Int
        get() = int("subs", SUBS_PER_LANGUAGE, SUBS_RANGE)
        set(v) = put { putInt("subs", v) }

    fun isOn(source: String) = try { prefs?.getBoolean("on.$source", true) } catch (_: Throwable) { null } ?: true
    fun setOn(source: String, on: Boolean) = put { putBoolean("on.$source", on) }

    fun restoreDefaults(sources: List<String>) = put {
        remove("atOnce"); remove("perSource"); remove("afterFirst"); remove("subs")
        sources.forEach { remove("on.$it") }
    }

    // ---- How sources have done ----

    class Stats(val tries: Int, val hits: Int, val avgFirstMs: Long, val lastLinks: Int, val test: String?)

    /** One source's answer to a play: [links] found, the first after [firstMs] (null when none). */
    @Synchronized
    fun record(source: String, links: Int, firstMs: Long?) {
        val p = prefs ?: return
        try {
            val e = p.edit()
            e.putInt("tries.$source", p.getInt("tries.$source", 0) + 1)
            e.putInt("last.$source", links)
            if (links > 0 && firstMs != null) {
                e.putInt("hits.$source", p.getInt("hits.$source", 0) + 1)
                e.putLong("ms.$source", p.getLong("ms.$source", 0L) + firstMs)
            }
            e.apply()
        } catch (_: Throwable) {}
    }

    /** A whole play: how long until the first link (null when nothing was found). */
    @Synchronized
    fun recordPlay(firstMs: Long?) = record(PLAYS, if (firstMs != null) 1 else 0, firstMs)

    fun stats(source: String): Stats {
        val p = prefs ?: return Stats(0, 0, 0, 0, null)
        return try {
            val hits = p.getInt("hits.$source", 0)
            Stats(
                p.getInt("tries.$source", 0), hits,
                if (hits > 0) p.getLong("ms.$source", 0L) / hits else 0L,
                p.getInt("last.$source", 0),
                p.getString("test.$source", null),
            )
        } catch (_: Throwable) {
            Stats(0, 0, 0, 0, null)
        }
    }

    fun plays() = stats(PLAYS)

    fun setTest(source: String, result: String) = put { putString("test.$source", result) }

    fun resetStats(sources: List<String>) = put {
        (sources + PLAYS).forEach { s -> listOf("tries", "hits", "ms", "last", "test").forEach { remove("$it.$s") } }
    }

    private const val PLAYS = "_plays"
}
