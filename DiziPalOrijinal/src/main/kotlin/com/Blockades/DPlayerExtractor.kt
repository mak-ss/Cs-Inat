package com.Blockades

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URI
import java.security.MessageDigest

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
        val uri = URI(url)
        val baseOrigin = "${uri.scheme}://${uri.host}"

        val pageHeaders = mapOf(
            "Referer" to (referer ?: "https://dizipal1829.com/"),
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        )

        val response = app.get(url, headers = pageHeaders)
        val html = response.text

        // 1. window.NP_CONFIG = { ... }; nesnesini ayıkla
        val configMatch = Regex("""window\.NP_CONFIG\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL).find(html)
        val configJson = configMatch?.groupValues?.get(1) ?: return
        val config = AppUtils.tryParseJson<NpConfig>(configJson) ?: return

        // 2. NP_GATE Proof-of-Work (PoW) hesapla:
        // JS Kodu: var _zrlu = String.fromCharCode(78, 74, 49, 65, 81, 78, 66, 109, 118, 106); -> "NJ1AQNBmvj"
        // (_cbu(_zb + _zrlu + _rhw + _zrlu)[2] & 4095) === 0
        val gateNonce = config.gate?.n
        val solvedPow = if (!gateNonce.isNullOrBlank()) solveNpGate(gateNonce) else ""

        val streamHeaders = mutableMapOf(
            "Referer" to url,
            "Origin" to baseOrigin,
            "User-Agent" to pageHeaders["User-Agent"]!!
        )
        if (solvedPow.isNotEmpty()) {
            streamHeaders["X-Gate"] = solvedPow
            streamHeaders["Cookie"] = "np_gate=$solvedPow"
        }

        // 3. Altyazıları ekle (nsub.php)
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

        // 4. Master M3U8 akışını çözümle (nm.php)
        config.sources?.forEach { source ->
            val masterUrl = source.master ?: return@forEach
            val sourceTitle = source.title ?: "Orijinal"

            M3u8Helper.generateM3u8(
                source = "$name ($sourceTitle)",
                streamUrl = masterUrl,
                referer = url,
                headers = streamHeaders
            ).forEach(callback)
        }
    }

    /**
     * HTML içindeki window.NP_GATE SHA-256 doğrulamasını çözer.
     * Salt: String.fromCharCode(78, 74, 49, 65, 81, 78, 66, 109, 118, 106) = "NJ1AQNBmvj"
     */
    private fun solveNpGate(zb: String): String {
        val zrlu = "NJ1AQNBmvj"
        val md = MessageDigest.getInstance("SHA-256")
        for (qh in 0 until 10_000_000) {
            val rhw = qh.toString()
            val input = "$zb$zrlu$rhw$zrlu".toByteArray(Charsets.UTF_8)
            val hash = md.digest(input)
            // JS'deki Uint8Array[2] & 4095 === 0 (Uint8Array'de bir eleman max 255 olduğu için hash[2] == 0 kontrolüdür)
            if (hash[2].toInt() == 0) {
                return rhw
            }
        }
        return ""
    }

    data class NpConfig(
        @JsonProperty("sources") val sources: List<NpSource>?,
        @JsonProperty("subtitles") val subtitles: List<NpSubtitle>?,
        @JsonProperty("gate") val gate: NpGate?
    )

    data class NpSource(
        @JsonProperty("title") val title: String?,
        @JsonProperty("master") val master: String?
    )

    data class NpSubtitle(
        @JsonProperty("label") val label: String?,
        @JsonProperty("url") val url: String?
    )

    data class NpGate(
        @JsonProperty("n") val n: String?,
        @JsonProperty("b") val b: Int?
    )
}
