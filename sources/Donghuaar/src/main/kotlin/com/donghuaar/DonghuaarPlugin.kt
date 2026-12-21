package com.donghuaar

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DonghuaarPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DonghuaarProvider())
        com.csasian.shared.CsSupport.maybeShow()
        if (!com.csasian.shared.CsLogos.onSkyStream) openSettings = { ctx -> com.csasian.shared.CsSwitcher.show(ctx) }
    }
}
