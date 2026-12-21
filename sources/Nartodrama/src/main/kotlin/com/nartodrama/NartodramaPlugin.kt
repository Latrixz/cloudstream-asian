package com.nartodrama

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NartodramaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(NartodramaProvider())
        com.csasian.shared.CsSupport.maybeShow()
        if (!com.csasian.shared.CsLogos.onSkyStream) openSettings = { ctx -> com.csasian.shared.CsSwitcher.show(ctx) }
    }
}
