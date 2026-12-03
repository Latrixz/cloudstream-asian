package com.streamplay

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * StreamPlay's settings: which of its sources it asks, how each has done (and a test of each),
 * how patient it is, and how many subtitles it keeps. Built in code, every control reachable with
 * a TV remote's arrows; standard Switch / SeekBar / clickable text so apps that draw plugin screens
 * themselves (StreamLah, SkyStream) understand it too.
 */
object StreamPlayScreen {
    fun show(context: Context, switchSource: ((Context) -> Unit)? = null) {
        try {
            StreamPlaySettings.init(context)
            Screen(context, switchSource).show()
        } catch (e: Throwable) {
            Toast.makeText(context, "StreamPlay: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** "Cinejoy CS" → "Cinejoy". */
    private fun shortName(name: String) = name.removeSuffix(" CS").trim()

    private fun seconds(ms: Long) = String.format(java.util.Locale.US, "%.1f s", ms / 1000.0)

    private class Screen(private val context: Context, private val switchSource: ((Context) -> Unit)?) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private lateinit var dialog: Dialog
        private val density = context.resources.displayMetrics.density
        private fun dp(v: Int) = (v * density).toInt()
        private fun dpf(v: Float) = v * density

        private val names = Members.names
        private val statLines = HashMap<String, TextView>()
        private lateinit var summary: TextView
        private var testing = false

        fun show() {
            dialog = Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setContentView(build())
            dialog.setOnDismissListener { scope.cancel() }
            dialog.show()
        }

        private fun reopen() {
            dialog.dismiss()
            Screen(context, switchSource).show()
        }

        private fun build(): View {
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(BG_TOP, BG_BOTTOM))
                setPadding(dp(28), dp(18), dp(28), dp(14))
            }
            // Header: title, how it's going, and the way out.
            val bar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val titles = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            titles.addView(text("StreamPlay settings", 20f, TEXT, BOLD))
            summary = text("", 12.5f, TEXT_2)
            titles.addView(summary, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(4) })
            bar.addView(titles, LinearLayout.LayoutParams(0, WRAP, 1f))
            switchSource?.let { open -> bar.addView(pill("Switch source") { dialog.dismiss(); open(context) }) }
            val close = pill("Close") { dialog.dismiss() }
            bar.addView(close)
            root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
            refreshSummary()

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(6), dp(16), dp(24))
            }

            // ---- Sources ----
            heading(body, "Sources")
            note(body, "StreamPlay asks every source that is on and shows all their links. Turn off one that keeps failing. " +
                "Test all asks each source for a well-known film (Inception).")
            val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val testAll = pill("Test all", first = true) { testAll() }
            actions.addView(testAll)
            actions.addView(pill("Turn all on") { names.forEach { StreamPlaySettings.setOn(it, true) }; reopen() })
            body.addView(actions, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8); bottomMargin = dp(6) })
            names.forEach { body.addView(sourceRow(it), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }) }

            // ---- Speed ----
            heading(body, "Speed")
            slider(body, "Sources asked at once", StreamPlaySettings.AT_ONCE_RANGE, StreamPlaySettings.atOnce, { "$it" },
                "Fewer is lighter for a TV box; more finds links sooner on a fast device.") { StreamPlaySettings.atOnce = it }
            slider(body, "Time each source gets", StreamPlaySettings.PER_SOURCE_RANGE, StreamPlaySettings.perSourceSeconds, { "$it s" },
                "A source that hasn't answered by then is left out.") { StreamPlaySettings.perSourceSeconds = it }
            slider(body, "Wait for more after the first link", StreamPlaySettings.AFTER_FIRST_RANGE, StreamPlaySettings.afterFirstSeconds, { "$it s" },
                "Apps that start playing only once every source has answered (StreamLah, SkyStream) stop waiting this long after the first link.") {
                StreamPlaySettings.afterFirstSeconds = it
            }

            // ---- Subtitles ----
            heading(body, "Subtitles")
            slider(body, "Subtitles kept per language", StreamPlaySettings.SUBS_RANGE, StreamPlaySettings.subsPerLanguage, { if (it == 0) "none" else "$it" },
                "Together the sources offer hundreds of subtitle files; this keeps the list short.") { StreamPlaySettings.subsPerLanguage = it }

            // ---- Reset ----
            heading(body, "Reset")
            val resets = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            resets.addView(pill("Restore defaults", first = true) {
                StreamPlaySettings.restoreDefaults(names)
                toast("Settings restored")
                reopen()
            })
            resets.addView(pill("Clear source stats") {
                StreamPlaySettings.resetStats(names)
                toast("Stats cleared")
                reopen()
            })
            body.addView(resets, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })

            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = true
                isFillViewport = true
                addView(body)
                background = rounded(PANEL, dpf(18f))
            }
            root.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(14) })
            root.post { testAll.requestFocus() }
            return root
        }

        // ---- Sources ----

        private fun sourceRow(name: String): View {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CARD, dpf(14f))
                setPadding(dp(16), dp(10), dp(16), dp(12))
            }
            val toggle = Switch(context).apply {
                text = shortName(name)
                textSize = 16f
                setTextColor(TEXT)
                typeface = MEDIUM
                isChecked = StreamPlaySettings.isOn(name)
                setOnCheckedChangeListener { _, on ->
                    if (!on && names.count { it != name && StreamPlaySettings.isOn(it) } == 0) {
                        // At least one has to stay on.
                        isChecked = true
                        toast("Keep at least one source on")
                        return@setOnCheckedChangeListener
                    }
                    StreamPlaySettings.setOn(name, on)
                    refreshSummary()
                }
                setOnFocusChangeListener { _, has ->
                    row.background = if (has) rounded(CARD_FOCUS, dpf(14f), dp(3), FOCUS_RING) else rounded(CARD, dpf(14f))
                }
            }
            row.addView(toggle, LinearLayout.LayoutParams(MATCH, WRAP))
            val stats = text(statsLine(name), 12.5f, TEXT_2)
            statLines[name] = stats
            row.addView(stats, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
            return row
        }

        private fun statsLine(name: String): String {
            val s = StreamPlaySettings.stats(name)
            val parts = ArrayList<String>()
            if (s.tries == 0) parts += "Not used for a play yet"
            else {
                parts += "Found links in ${s.hits} of ${s.tries} ${if (s.tries == 1) "play" else "plays"}"
                if (s.hits > 0) parts += "first link in ${seconds(s.avgFirstMs)} on average"
            }
            s.test?.let { parts += it }
            return parts.joinToString("  ·  ")
        }

        private fun refreshSummary() {
            val on = names.count { StreamPlaySettings.isOn(it) }
            val p = StreamPlaySettings.plays()
            val speed = if (p.hits > 0) "  ·  first link usually in ${seconds(p.avgFirstMs)} (${p.tries} plays)" else ""
            summary.text = "$on of ${names.size} sources on$speed"
        }

        private fun testAll() {
            if (testing) return
            testing = true
            toast("Testing ${names.size} sources…")
            names.forEach { statLines[it]?.text = "Waiting to be tested…" }
            scope.launch {
                val gate = Semaphore(StreamPlaySettings.atOnce)
                names.map { name ->
                    async {
                        gate.withPermit {
                            statLines[name]?.text = "Testing…"
                            val t = try { withContext(Dispatchers.IO) { Members.test(name) } } catch (e: Throwable) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                Members.Tested(0, null, 0, e.message)
                            }
                            val result = when {
                                t.links > 0 -> "Test: ${t.links} ${if (t.links == 1) "link" else "links"}, first in ${seconds(t.firstMs ?: t.tookMs)}"
                                t.error != null -> "Test: failed (${t.error.take(60)})"
                                else -> "Test: no links in ${seconds(t.tookMs)}"
                            }
                            StreamPlaySettings.setTest(name, result)
                            statLines[name]?.text = statsLine(name)
                            t.links > 0
                        }
                    }
                }.awaitAll().let { ok -> toast("${ok.count { it }} of ${names.size} sources found links") }
                testing = false
            }
        }

        // ---- Pieces ----

        private fun heading(body: LinearLayout, title: String) {
            body.addView(text(title, 17f, TEXT, BOLD), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(if (body.childCount == 0) 8 else 26) })
        }

        private fun note(body: LinearLayout, words: String) {
            body.addView(text(words, 12.5f, TEXT_2), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        }

        /** A labelled slider over [range], saving as it moves; the arrows move it a step at a time. */
        private fun slider(body: LinearLayout, label: String, range: IntRange, value: Int, shown: (Int) -> String, hint: String, save: (Int) -> Unit) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CARD, dpf(14f))
                setPadding(dp(16), dp(10), dp(16), dp(12))
            }
            val title = text("$label: ${shown(value)}", 15f, TEXT, MEDIUM)
            box.addView(title)
            val bar = SeekBar(context).apply {
                max = range.last - range.first
                progress = value - range.first
                keyProgressIncrement = 1
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        val v = range.first + p
                        title.text = "$label: ${shown(v)}"
                        save(v)
                        if (label.startsWith("Sources")) refreshSummary()
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
                setOnFocusChangeListener { _, has ->
                    box.background = if (has) rounded(CARD_FOCUS, dpf(14f), dp(3), FOCUS_RING) else rounded(CARD, dpf(14f))
                }
            }
            box.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
            box.addView(text(hint, 12f, TEXT_2), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
            body.addView(box, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        }

        private fun pill(label: String, first: Boolean = false, onClick: () -> Unit) = text(label, 14f, TEXT, MEDIUM).apply {
            gravity = Gravity.CENTER
            val r = dpf(22f)
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(Color.parseColor("#26FFFFFF"), r, dp(3), FOCUS_RING))
                addState(intArrayOf(), rounded(Color.TRANSPARENT, r, dp(1) + 1, OUTLINE))
            }
            setPadding(dp(18), 0, dp(18), 0)
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(WRAP, dp(40)).apply { if (!first) leftMargin = dp(10) }
        }

        private fun text(value: String, sp: Float, color: Int, face: Typeface? = null) = TextView(context).apply {
            text = value
            textSize = sp
            setTextColor(color)
            if (face != null) typeface = face
        }

        private fun toast(words: String) = Toast.makeText(context, words, Toast.LENGTH_SHORT).show()
    }

    private fun rounded(color: Int, radius: Float, strokePx: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (strokePx > 0) setStroke(strokePx, strokeColor)
    }

    // Same palette as CS Asian's other screens.
    private val BG_TOP = Color.parseColor("#0E0B24")
    private val BG_BOTTOM = Color.parseColor("#1A1546")
    private val PANEL = Color.parseColor("#0AFFFFFF")
    private val CARD = Color.parseColor("#231E4A")
    private val CARD_FOCUS = Color.parseColor("#2F2963")
    private val TEXT = Color.WHITE
    private val TEXT_2 = Color.parseColor("#B9B3E6")
    private val OUTLINE = Color.parseColor("#4DB9B3E6")
    private val FOCUS_RING = Color.WHITE
    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val BOLD: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
}
