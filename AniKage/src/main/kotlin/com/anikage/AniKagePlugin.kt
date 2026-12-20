package com.anikage

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.anikage.settings.ScheduleScreen

@CloudstreamPlugin
class AniKagePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AniKageProvider())
        registerExtractorAPI(Lyra())
        registerExtractorAPI(Kage())
        registerExtractorAPI(Nova())
        registerExtractorAPI(Vega())
        registerExtractorAPI(Orion())
        openSettings = { ctx ->
            ScheduleScreen(ctx).show()
        }
    }
}
