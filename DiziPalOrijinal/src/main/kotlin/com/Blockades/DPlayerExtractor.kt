package com.Blockades

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

open class DPlayerExtractor : ExtractorApi() {
    override val name = "DPlayer"
    override val mainUrl = "https://four.dplayer82.site"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val headers = mapOf(
            "Referer" to (referer ?: "https://dizipal1829.com/"),
            "User-Agent" to USER_AGENT
        )

        val response = app.get(url, headers = headers)
        val html = response.text

        // window.NP_CONFIG = { ... }; bloğunu ayıkla
        val configRegex = Regex("""window\.NP_CONFIG\s*=\s*(\{.*?\});\s*window\.localStorage2""", RegexOption.DOT_MATCHES_ALL)
        val configJson = configRegex.find(html)?.groupValues?.get(1) ?: return

        val config = AppUtils.tryParseJson<NpConfig>(configJson) ?: return

        // 1. Altyazıları ekle (nsub.php)
        config.subtitles?.forEach { sub ->
            if (!sub.url.isNullOrBlank()) {
                subtitleCallback.invoke(
                    SubtitleFile(
                        lang = sub.label ?: "Türkçe",
                        url = sub.url
                    )
                )
            }
        }

        // 2. Video kaynaklarını (nm.php -> M3U8) ekle
        config.sources?.forEach { source ->
            val masterUrl = source.master ?: return@forEach
            val sourceLabel = source.title ?: "Orijinal"

            M3u8Helper.generateM3u8(
                source = "$name - $sourceLabel",
                streamUrl = masterUrl,
                referer = url,
                headers = mapOf(
                    "Referer" to url,
                    "Origin" to mainUrl
                )
            ).forEach(callback)
        }
    }

    data class NpConfig(
        @JsonProperty("title") val title: String?,
        @JsonProperty("subtitle") val subtitle: String?,
        @JsonProperty("sources") val sources: List<NpSource>?,
        @JsonProperty("subtitles") val subtitles: List<NpSubtitle>?,
        @JsonProperty("gate") val gate: NpGate?
    )

    data class NpSource(
        @JsonProperty("title") val title: String?,
        @JsonProperty("kind") val kind: String?,
        @JsonProperty("master") val master: String?
    )

    data class NpSubtitle(
        @JsonProperty("label") val label: String?,
        @JsonProperty("lang") val lang: String?,
        @JsonProperty("url") val url: String?
    )

    data class NpGate(
        @JsonProperty("n") val nonce: String?,
        @JsonProperty("b") val bits: Int?
    )
}
