package com.cableav

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CableavPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CableavProvider())
    }
}
