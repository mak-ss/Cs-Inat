package com.Blockades

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper

class DiziPalOrijinalPlayer : ExtractorApi() {
    override val name = "DiziPalOrijinalPlayer"
    override val mainUrl = "https://four.dplayer82.site"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // NP_CONFIG zaten DiziPal.loadLinks'te işleniyor; bu extractor sadece fallback.
        M3u8Helper.generateM3u8(name, url, referer ?: mainUrl).forEach(callback)
    }
}
