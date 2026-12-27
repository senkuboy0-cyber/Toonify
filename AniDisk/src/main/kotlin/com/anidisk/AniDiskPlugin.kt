package com.anidisk

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

// Entry point of the AniDisk plugin.
// Registers the main provider and the extractors used by its servers.
@CloudstreamPlugin
class AniDiskPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(AniDiskProvider())
        registerExtractorAPI(EarnVids())
        registerExtractorAPI(StreamHg())
        registerExtractorAPI(Abyss())
    }
}
