package com.Blockades

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class DiziPalOrijinalPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DiziPalOrijinal())
        registerExtractorAPI(DPlayerExtractor())
        registerExtractorAPI(OneDPlayer())
        registerExtractorAPI(TwoDPlayer())
        registerExtractorAPI(ThreeDPlayer())
        registerExtractorAPI(FiveDPlayer())
    }
}

class OneDPlayer : DPlayerExtractor() { override val mainUrl = "https://one.dplayer82.site" }
class TwoDPlayer : DPlayerExtractor() { override val mainUrl = "https://two.dplayer82.site" }
class ThreeDPlayer : DPlayerExtractor() { override val mainUrl = "https://three.dplayer82.site" }
class FiveDPlayer : DPlayerExtractor() { override val mainUrl = "https://five.dplayer82.site" }
