package com.avple

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AvplePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AvpleProvider())
    }
}
