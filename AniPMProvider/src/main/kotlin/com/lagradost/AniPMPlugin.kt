package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AniPMPlugin : Plugin() {
    override fun load(context: Context) {
        // Registers the AniPM provider so it appears in CloudStream
        registerMainAPI(AniPMProvider())
    }
}
