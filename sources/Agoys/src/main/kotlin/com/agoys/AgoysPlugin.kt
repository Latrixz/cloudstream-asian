package com.agoys

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AgoysPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AgoysProvider())
        com.csasian.shared.CsSupport.maybeShow()
        if (!com.csasian.shared.CsLogos.onSkyStream) openSettings = { ctx -> com.csasian.shared.CsSwitcher.show(ctx) }
    }
}
