package com.streamplay

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class StreamPlayPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(StreamPlayProvider())
        registerMainAPI(StreamPlayAnimeProvider())
        StreamPlaySettings.init(context)
        com.csasian.shared.CsSupport.maybeShow()
        // ⚙ opens StreamPlay's settings; from there "Switch source" opens the source switcher
        // (not on SkyStream, which can't switch its home source from a plugin).
        val switcher: ((Context) -> Unit)? =
            if (com.csasian.shared.CsLogos.onSkyStream) null else { ctx -> com.csasian.shared.CsSwitcher.show(ctx) }
        openSettings = { ctx -> StreamPlayScreen.show(ctx, switcher) }
    }
}
