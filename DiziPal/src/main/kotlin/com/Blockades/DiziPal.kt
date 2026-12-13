// ! Bu araç @keyiflerolsun tarafından | @KekikAkademi için yazılmıştır.

package com.personalrepo.dizipal

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.fixUrl
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.IOException
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

// =====================================================================================
//  MODEL
// =====================================================================================
data class SearchItem(
    @com.fasterxml.jackson.annotation.JsonProperty("object_id") val id: Int = 0,
    @com.fasterxml.jackson.annotation.JsonProperty("object_name") val title: String = "",
    @com.fasterxml.jackson.annotation.JsonProperty("object_alternative_name") val trTitle: String? = null,
    @com.fasterxml.jackson.annotation.JsonProperty("object_poster_url") val poster: String? = null,
    @com.fasterxml.jackson.annotation.JsonProperty("object_categories") val genres: String? = null,
    @com.fasterxml.jackson.annotation.JsonProperty("object_related_imdb_point") val imdb: Double? = null,
    @com.fasterxml.jackson.annotation.JsonProperty("object_release_year") val year: Int? = null,
    @com.fasterxml.jackson.annotation.JsonProperty("used_type") val type: String = "",
    @com.fasterxml.jackson.annotation.JsonProperty("used_slug") val slug: String = "",
)

// =====================================================================================
//  PROVIDER
// =====================================================================================
class Dizipal : MainAPI() {
    override var mainUrl = BASE_URL
    override var name = "DiziPal"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    // ! CloudFlare bypass
    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 150L
    override var sequentialMainPageScrollDelay = 150L

    private val browserHosts: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())

    private fun looksLikeChallenge(code: Int, cfMitigated: String?, body: String): Boolean {
        if (cfMitigated.equals("challenge", ignoreCase = true)) return true
        if (code != 403 && code != 503) return false
        return body.contains("Just a moment", true) ||
            body.contains("challenges.cloudflare.com", true) ||
            body.contains("cf-chl-", true)
    }

    private suspend fun fetchText(
        url: String,
        method: String = "GET",
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val host = URI(url).host ?: ""
        if (host !in browserHosts) {
            val headers = getHeaders() + extraHeaders
            val res = if (method == "POST") {
                app.post(
                    url, headers = headers, timeout = HTTP_TIMEOUT_S,
                    requestBody = (body ?: "").toRequestBody("application/json; charset=utf-8".toMediaType())
                )
            } else {
                app.get(url, headers = headers, timeout = HTTP_TIMEOUT_S)
            }
            val text = res.text
            if (!looksLikeChallenge(res.code, res.headers["Cf-Mitigated"], text)) return text
            Log.w("DiziPal", "Cloudflare doğrudan isteği engelledi, tarayıcıya geçiliyor: $host")
            browserHosts.add(host)
        }
        val r = BrowserFetcher.fetch(url, method, extraHeaders, body)
        if (looksLikeChallenge(r.status, null, r.body)) throw IOException(CF_FAILED_MESSAGE)
        return r.body
    }

    override val mainPage = mainPageOf(
        "/yabanci-dizi-izle" to "Yeni Diziler",
        "/film-izle" to "Yeni Filmler",
        "/trendler" to "Trendler",
        "/kesfet" to "Keşfet",
        "/platform-bolumler/netflix" to "Netflix",
        "/platform-bolumler/prime" to "Amazon Prime",
        "/platform-bolumler/max" to "Max",
        "/platform-bolumler/disneyplus" to "Disney+",
        "/platform-bolumler/exxen" to "Exxen",
        "/platform-bolumler/apple-tv" to "Apple TV+",
        "/platform-bolumler/tabii" to "Tabii",
        "/platform-bolumler/gain" to "GAİN",
        "/platform-bolumler/tod" to "TOD (beIN)"
    )

    private fun resolveTargetUrl(raw: String): String {
        val cleanBase = mainUrl.trimEnd('/')
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val pathStart = raw.indexOf('/', startIndex = raw.indexOf("://") + 3)
            return if (pathStart >= 0) cleanBase + raw.substring(pathStart) else cleanBase
        }
        val rel = if (raw.startsWith("/")) raw else "/$raw"
        return cleanBase + rel
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val categoryUrl = resolveTargetUrl(request.data)
        val url = if (page > 1) {
            if (categoryUrl.contains("?")) "${categoryUrl}&page=$page" else "${categoryUrl}?page=$page"
        } else {
            categoryUrl
        }

        val document = Jsoup.parse(fetchText(url), url)
        val home = mutableListOf<SearchResponse>()

        document.select("a.tc").forEach { element ->
            element.toCardSearchResult()?.let { res ->
                if (home.none { it.url == res.url }) home.add(res)
            }
        }

        if (home.isEmpty()) {
            document.select("a[href*='/series/'], a[href*='/movies/']").forEach { element ->
                element.toCardSearchResult()?.let { res ->
                    if (home.none { it.url == res.url }) home.add(res)
                }
            }
        }

        return newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    private fun Element.toCardSearchResult(): SearchResponse? {
        val href = fixUrlNull(this.attr("href")) ?: return null
        if (!href.contains("/series/") && !href.contains("/movies/") && !href.contains("/bolum/")) return null

        val title = this.selectFirst("span.tt")?.text()?.trim()
            ?: this.selectFirst("span.ft1")?.text()?.trim()
            ?: this.selectFirst("span.tn")?.text()?.trim()
            ?: this.attr("aria-label").substringBefore(",").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val imgEl = this.selectFirst("img")
        val posterUrl = fixUrlNull(imgEl?.attr("src")?.ifEmpty { null } ?: imgEl?.attr("data-src"))

        return when {
            href.contains("/series/") -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
            href.contains("/movies/") -> newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
            href.contains("/bolum/") -> {
                val seriesUrl = href.substringBeforeLast("-").replace("/bolum/", "/series/")
                newTvSeriesSearchResponse(title, seriesUrl, TvType.TvSeries) { this.posterUrl = posterUrl }
            }
            else -> null
        }
    }

    private fun SearchItem.toPostSearchResult(): SearchResponse {
        val href = if (this.slug.startsWith("http")) this.slug
        else "${mainUrl.trimEnd('/')}/${this.slug.trimStart('/')}"

        return if (this.type.equals("series", true) || href.contains("/series/")) {
            newTvSeriesSearchResponse(this.title, href, TvType.TvSeries) { this.posterUrl = this@toPostSearchResult.poster }
        } else {
            newMovieSearchResponse(this.title, href, TvType.Movie) { this.posterUrl = this@toPostSearchResult.poster }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val jsonPayload = jacksonObjectMapper().writeValueAsString(
                mapOf("action" to "searchContent", "params" to listOf(query))
            )
            val responseText = fetchText(
                "${mainUrl}/api/mj",
                method = "POST",
                body = jsonPayload,
                extraHeaders = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json, text/plain, */*",
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl
                )
            )

            val mapper = jacksonObjectMapper()
            val rootNode = mapper.readTree(responseText)
            val resultArrayNode = rootNode.get("result") ?: return emptyList()
            if (!resultArrayNode.isArray) return emptyList()

            val items: List<SearchItem> = mapper.readValue(resultArrayNode.traverse())
            items.map { it.toPostSearchResult() }
        } catch (e: Exception) {
            Log.e("DiziPal", "Arama Hatası: ${e.message}")
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val targetUrl = resolveTargetUrl(url)
        val document = Jsoup.parse(fetchText(targetUrl), targetUrl)
        val html = document.html()

        val isSeries = targetUrl.contains("/series/")
        val schemaType = if (isSeries) "TVSeries" else "Movie"
        val jsonLd = extractJsonLd(html, schemaType)

        val title = jsonLd?.optString("name")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("div.flex h2")?.text()?.trim()
            ?: document.selectFirst("span.tt")?.text()?.trim()
            ?: return null

        val poster = jsonLd?.optString("image")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("div.hero img")?.attr("src")
            ?: document.selectFirst("div.fr img")?.attr("src")
            ?: document.selectFirst("div.page-top img[alt]")?.attr("src")

        val plot = jsonLd?.optString("description")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("div.summary p")?.text()?.trim()
            ?: document.selectFirst("p.plot")?.text()?.trim()

        val year = jsonLd?.optString("datePublished")?.take(4)?.toIntOrNull()
            ?: document.selectXpath("//div[text()='Yıl']//following-sibling::div").text().trim().toIntOrNull()
            ?: Regex("""\b(19\d\d|20\d\d)\b""").find(html)?.groupValues?.get(1)?.toIntOrNull()

        return if (isSeries) {
            val episodes = mutableListOf<Episode>()

            val containsSeason = jsonLd?.opt("containsSeason")
            if (containsSeason is JSONArray) {
                for (sIdx in 0 until containsSeason.length()) {
                    val seasonObj = containsSeason.optJSONObject(sIdx) ?: continue
                    val sNum = seasonObj.optInt("seasonNumber", sIdx + 1)
                    val epArr = seasonObj.optJSONArray("episode") ?: continue
                    for (eIdx in 0 until epArr.length()) {
                        val epObj = epArr.optJSONObject(eIdx) ?: continue
                        val epUrl = epObj.optString("url")
                        if (epUrl.isBlank()) continue
                        val epName = epObj.optString("name", "${eIdx + 1}. Bölüm")
                        val epNum = epObj.optInt("episodeNumber", eIdx + 1)
                        episodes.add(newEpisode(epUrl) {
                            this.name = epName
                            this.season = sNum
                            this.episode = epNum
                            this.description = epObj.optString("description").takeIf { it.isNotBlank() }
                        })
                    }
                }
            } else if (containsSeason is JSONObject) {
                val sNum = containsSeason.optInt("seasonNumber", 1)
                val epArr = containsSeason.optJSONArray("episode")
                if (epArr != null) {
                    for (eIdx in 0 until epArr.length()) {
                        val epObj = epArr.optJSONObject(eIdx) ?: continue
                        val epUrl = epObj.optString("url")
                        if (epUrl.isBlank()) continue
                        val epName = epObj.optString("name", "${eIdx + 1}. Bölüm")
                        val epNum = epObj.optInt("episodeNumber", eIdx + 1)
                        episodes.add(newEpisode(epUrl) {
                            this.name = epName
                            this.season = sNum
                            this.episode = epNum
                            this.description = epObj.optString("description").takeIf { it.isNotBlank() }
                        })
                    }
                }
            }

            if (episodes.isEmpty()) {
                document.select("a[href*='/bolum/']").forEach { link ->
                    val epHref = fixUrlNull(link.attr("href")) ?: return@forEach
                    val text = link.text().trim()
                    val sNum = Regex("""(\d+)\.\s*Sezon""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""(\d+)x\d+""").find(epHref)?.groupValues?.get(1)?.toIntOrNull()
                    val eNum = Regex("""(\d+)\.\s*Bölüm""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""\d+x(\d+)""").find(epHref)?.groupValues?.get(1)?.toIntOrNull()
                    val epName = link.selectFirst("h2, span.tn, span.tt")?.text()?.trim() ?: text.ifEmpty { "Bölüm" }
                    if (episodes.none { it.data == epHref }) {
                        episodes.add(newEpisode(epHref) {
                            this.name = epName
                            this.season = sNum
                            this.episode = eNum
                        })
                    }
                }
            }

            newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
            }
        } else {
            newMovieLoadResponse(title, targetUrl, TvType.Movie, targetUrl) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
            }
        }
    }

    private fun extractJsonLd(html: String, targetType: String): JSONObject? {
        val pos = html.indexOf("\"@type\":\"$targetType\"")
        if (pos == -1) return null

        var start = pos
        while (start > 0 && html[start] != '{') start--

        var braceCount = 0
        var end = start
        for (i in start until html.length) {
            when (html[i]) {
                '{' -> braceCount++
                '}' -> {
                    braceCount--
                    if (braceCount == 0) { end = i + 1; break }
                }
            }
        }

        return try { JSONObject(html.substring(start, end)) } catch (_: Exception) { null }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val targetUrl = resolveTargetUrl(data)
        Log.d("DiziPal", "--> loadLinks ÇAĞRILDI. Gelen URL: $targetUrl")
        val html = fetchText(targetUrl)
        val pageDoc = Jsoup.parse(html, targetUrl)

        val ctMatch = Regex("""\\*"ciphertext\\*"\s*:\s*\\*"([^\\"]+)\\*"""").find(html)?.groupValues?.get(1)
        val ivMatch = Regex("""\\*"iv\\*"\s*:\s*\\*"([^\\"]+)\\*"""").find(html)?.groupValues?.get(1)
        val saltMatch = Regex("""\\*"salt\\*"\s*:\s*\\*"([^\\"]+)\\*"""").find(html)?.groupValues?.get(1)
        val keyMatch = Regex("""\\*"k\\*"\s*:\s*\\*"([A-Za-z0-9]{40,})\\*"""").find(html)?.groupValues?.get(1)

        val passphrase = keyMatch ?: DEFAULT_PASSPHRASE

        var iframeUrl = if (ctMatch != null && ivMatch != null && saltMatch != null) {
            Log.d("DiziPal", "--> Şifreli veri bulundu, decrypt işlemine geçiliyor...")
            decryptDizipalParams(ctMatch, ivMatch, saltMatch, passphrase)
        } else {
            val encryptedText = pageDoc.selectFirst("div[data-rm-k=true]")?.text() ?: ""
            if (encryptedText.isNotEmpty()) {
                decryptDizipalData(encryptedText)
            } else {
                pageDoc.selectFirst("iframe")?.attr("src") ?: ""
            }
        }

        if (iframeUrl.isNotEmpty()) {
            iframeUrl = when {
                iframeUrl.startsWith("//") -> "https:$iframeUrl"
                iframeUrl.startsWith("://") -> "https$iframeUrl"
                !iframeUrl.startsWith("http") -> "https://$iframeUrl"
                else -> iframeUrl
            }
            Log.d("DiziPal", "--> Extractor'a gönderilen Final URL: $iframeUrl")
            DizipalPlayer().getUrl(iframeUrl, targetUrl, subtitleCallback, callback)
        } else {
            Log.e("DiziPal", "--> HATA: iframeUrl tamamen BOŞ. Video linki bulunamadı!")
        }
        return true
    }

    private fun String.decodeHex(): ByteArray {
        check(length % 2 == 0) { "Hex string çift uzunlukta olmalıdır" }
        return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun decryptDizipalParams(ctB64: String, ivHex: String, saltHex: String, passphrase: String): String {
        return try {
            val salt = saltHex.decodeHex()
            val iv = ivHex.decodeHex()
            val ciphertext = Base64.decode(ctB64, Base64.DEFAULT)

            val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            val spec = javax.crypto.spec.PBEKeySpec(passphrase.toCharArray(), salt, 999, 256)
            val secretKey = factory.generateSecret(spec)
            val secret = javax.crypto.spec.SecretKeySpec(secretKey.encoded, "AES")

            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secret, javax.crypto.spec.IvParameterSpec(iv))

            String(cipher.doFinal(ciphertext), Charsets.UTF_8).replace("\\/", "/")
        } catch (e: Exception) {
            Log.e("DiziPal", "--> Decryption Hatası: ${e.message}")
            ""
        }
    }

    private fun decryptDizipalData(rawJsonText: String): String {
        return try {
            val ctMatch = """"ciphertext"\s*:\s*"([^"]+)"""".toRegex().find(rawJsonText)?.groupValues?.get(1) ?: return ""
            val ivMatch = """"iv"\s*:\s*"([^"]+)"""".toRegex().find(rawJsonText)?.groupValues?.get(1) ?: return ""
            val saltMatch = """"salt"\s*:\s*"([^"]+)"""".toRegex().find(rawJsonText)?.groupValues?.get(1) ?: return ""
            decryptDizipalParams(ctMatch, ivMatch, saltMatch, DEFAULT_PASSPHRASE)
        } catch (e: Exception) {
            Log.e("DiziPal", "--> HATA: Decryption sırasında Exception: ${e.message}")
            ""
        }
    }

    private fun getHeaders(): Map<String, String> = mapOf(
        "User-Agent" to (WebViewResolver.webViewUserAgent ?: FALLBACK_USER_AGENT),
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8",
        "Referer" to mainUrl
    )

    companion object {
        const val BASE_URL = "https://dizipal1603.com"
        private const val HTTP_TIMEOUT_S = 15L
        private const val CF_FAILED_MESSAGE =
            "DiziPal: site bu ağda hem uygulamayı hem tarayıcıyı engelliyor (Cloudflare). " +
                "\"Tarayıcıda aç\" ile siteyi bir kez açıp doğrulamayı tamamlayın, sonra \"Yeniden bağlan\"a basın."
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private const val DEFAULT_PASSPHRASE =
            "3hPn4uCjTVtfYWcjIcoJQ4cL1WWk1qxXI39egLYOmNv6IblA7eKJz68uU3eLzux1biZLCms0quEjTYniGv5z1JcKbNIsDQFSeIZOBZJz4is6pD7UyWDggWWzTLBQbHcQFpBQdClnuQaMNUHtLHTpzCvZy33p6I7wFBvL4fnXBYH84aUIyWGTRvM2G5cfoNf4705tO2kv"
    }
}

// =====================================================================================
//  EXTRACTOR
// =====================================================================================
class DizipalPlayer : ExtractorApi() {
    override var name = "DizipalPlayer"
    override var mainUrl = Dizipal.BASE_URL
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val defaultHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Referer" to (referer ?: ""),
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8"
        )

        val response = app.get(url, referer = referer, headers = defaultHeaders).text

        val domain = Regex("""https?://[^/]+""").find(url)?.value ?: Dizipal.BASE_URL
        val subUrls = mutableSetOf<String>()

        // 1. Yeni NP_CONFIG formatı
        val npConfigMatch = Regex("""window\.NP_CONFIG\s*=\s*(\{.*?\});\s*window\.""", RegexOption.DOT_MATCHES_ALL).find(response)
            ?: Regex("""window\.NP_CONFIG\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL).find(response)

        if (npConfigMatch != null) {
            try {
                val npJson = JSONObject(npConfigMatch.groupValues[1])

                val gateObj = npJson.optJSONObject("gate")
                val gateN = gateObj?.optString("n")
                val gateB = gateObj?.optInt("b", 12) ?: 12

                val token = if (!gateN.isNullOrEmpty()) calculateGateToken(response, gateN, gateB) else ""
                Log.d("DiziPal", "--> Gate token: '$token' (n=$gateN, b=$gateB)")

                npJson.optJSONArray("subtitles")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        var subUrl = obj.optString("url")
                        val label = obj.optString("label", "Altyazı")
                        if (subUrl.isEmpty()) continue
                        if (token.isNotEmpty()) {
                            subUrl += (if (subUrl.contains("?")) "&" else "?") + "p=$token"
                        }
                        if (subUrls.add(subUrl)) {
                            subtitleCallback.invoke(newSubtitleFile(label, fixUrl(subUrl)) {
                                this.headers = mapOf(
                                    "Origin" to domain,
                                    "Referer" to url,
                                    "User-Agent" to defaultHeaders["User-Agent"]!!
                                )
                            })
                        }
                    }
                }

                npJson.optJSONArray("sources")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        var masterUrl = obj.optString("master")
                        if (masterUrl.isEmpty()) continue
                        val title = obj.optString("title", "DPlayer")
                        masterUrl = when {
                            masterUrl.startsWith("//") -> "https:$masterUrl"
                            !masterUrl.startsWith("http") -> "$domain/$masterUrl".replace("//", "/").replace("https:/", "https://")
                            else -> masterUrl
                        }
                        if (token.isNotEmpty()) {
                            masterUrl += (if (masterUrl.contains("?")) "&" else "?") + "p=$token"
                        }
                        Log.d("DiziPal", "--> Master Video URL: $masterUrl")
                        callback.invoke(newExtractorLink(name, "$name ($title)", masterUrl, ExtractorLinkType.M3U8) {
                            this.referer = url
                            this.headers = mapOf(
                                "Origin" to domain,
                                "Referer" to url,
                                "User-Agent" to defaultHeaders["User-Agent"]!!
                            )
                            this.quality = Qualities.Unknown.value
                        })
                    }
                }
            } catch (e: Exception) {
                Log.e("DiziPal", "--> NP_CONFIG parse hatası: ${e.message}")
            }
        }

        // 2. Eski openPlayer formatı
        val openPlayerRegex = """window\.openPlayer\s*\(\s*['"]([^'"]+)['"]""".toRegex()

        Regex(""""file":"((?:\\\\\"|[^"])+)","label":"((?:\\\\\"|[^"])+)"""").findAll(response).forEach {
            val (subUrlExt, subLangExt) = it.destructured
            val subUrl = subUrlExt.replace("\\/", "/").replace("\\u0026", "&").replace("\\", "")
            val subLang = subLangExt
                .replace("\\u0131", "ı").replace("\\u0130", "İ")
                .replace("\\u00fc", "ü").replace("\\u00e7", "ç")
                .replace("\\u011f", "ğ").replace("\\u015f", "ş")
            if (!subUrls.add(subUrl)) return@forEach
            subtitleCallback.invoke(newSubtitleFile(subLang, fixUrl(subUrl)) {
                headers = mapOf(
                    "Referer" to url,
                    "User-Agent" to defaultHeaders["User-Agent"]!!
                )
            })
        }

        val playlistId = openPlayerRegex.find(response)?.groupValues?.get(1)
        if (playlistId != null) {
            val apiUrl = "$domain/source2.php?v=$playlistId"
            Log.d("DiziPal", "--> apiUrl: $apiUrl")
            val apiResponse = app.get(apiUrl, referer = url, headers = defaultHeaders).text

            Regex(""""file"\s*:\s*"([^"]+)"""").findAll(apiResponse).forEach { match ->
                var fileUrl = match.groupValues[1].replace("\\/", "/")
                fileUrl = when {
                    fileUrl.startsWith("//") -> "https:$fileUrl"
                    !fileUrl.startsWith("http") -> "https://$fileUrl"
                    else -> fileUrl
                }
                if (fileUrl.contains("m.php")) fileUrl = fileUrl.replace("m.php", "master.m3u8")
                Log.d("DiziPal", "--> fileUrl: $fileUrl")
                callback.invoke(newExtractorLink(name, "DPlayer (Auto)", fileUrl, ExtractorLinkType.M3U8) {
                    this.referer = url
                    this.headers = mapOf(
                        "Origin" to domain,
                        "Referer" to url,
                        "User-Agent" to defaultHeaders["User-Agent"]!!
                    )
                    this.quality = Qualities.Unknown.value
                })
            }
        }
    }

    private fun calculateGateToken(html: String, gateN: String, gateB: Int): String {
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val gateMatch = Regex("""window\.NP_GATE\s*=\s*function\s*\(([^)]+)\)\s*\{(.*?)\};""", RegexOption.DOT_MATCHES_ALL).find(html)

            var radix = 10
            var wordIdx = 0
            var mask: Int? = null
            var shift = 32 - gateB
            var prefix = "$gateN:"
            var suffix = ""

            if (gateMatch != null) {
                val params = gateMatch.groupValues[1].split(",").map { it.trim() }
                val pN = params.getOrNull(0) ?: "_oh"
                val pHash = params.getOrNull(1) ?: "_cng"
                val body = gateMatch.groupValues[2]

                val saltMatch = Regex("""var\s+([A-Za-z0-9_$]+)\s*=\s*String\.fromCharCode\(([\d,\s]+)\)""").find(body)
                val saltVar = saltMatch?.groupValues?.get(1) ?: ""
                val saltVal = saltMatch?.groupValues?.get(2)?.split(",")
                    ?.mapNotNull { it.trim().toIntOrNull()?.toChar() }?.joinToString("") ?: ""

                val radixMatch = Regex("""var\s+([A-Za-z0-9_$]+)\s*=\s*[A-Za-z0-9_$]+\.toString\((\d+)\)""").find(body)
                val nonceVar = radixMatch?.groupValues?.get(1) ?: ""
                radix = radixMatch?.groupValues?.get(2)?.toIntOrNull() ?: 10

                val callMatch = Regex(Regex.escape(pHash) + """\(([^)]+)\)\[(\d+)\]""").find(body)
                val exprStr = callMatch?.groupValues?.get(1) ?: "$saltVar+$pN+'.'+$nonceVar"
                wordIdx = callMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0

                mask = Regex("""\]\s*&\s*(\d+)\s*\)\s*===\s*0""").find(body)?.groupValues?.get(1)?.toIntOrNull()
                val shiftMatch = Regex("""\]\s*>>>\s*(\d+)\s*\)\s*===\s*0""").find(body)?.groupValues?.get(1)?.toIntOrNull()
                if (shiftMatch != null) shift = shiftMatch

                val parts = exprStr.split("+").map { it.trim() }
                val pre = StringBuilder()
                val suf = StringBuilder()
                var seenNonce = false
                for (p in parts) {
                    if (p == nonceVar && nonceVar.isNotEmpty()) { seenNonce = true; continue }
                    val resolved = when {
                        p == pN -> gateN
                        p == saltVar && saltVar.isNotEmpty() -> saltVal
                        (p.startsWith("'") && p.endsWith("'")) || (p.startsWith("\"") && p.endsWith("\"")) -> p.substring(1, p.length - 1)
                        else -> ""
                    }
                    if (!seenNonce) pre.append(resolved) else suf.append(resolved)
                }
                if (seenNonce) { prefix = pre.toString(); suffix = suf.toString() }
            }

            val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
            val suffixBytes = suffix.toByteArray(Charsets.UTF_8)
            val byteOffset = (wordIdx.coerceIn(0, 7)) * 4

            for (i in 0 until 10_000_000) {
                val nonce = i.toString(radix)
                md.reset()
                md.update(prefixBytes)
                md.update(nonce.toByteArray(Charsets.UTF_8))
                if (suffixBytes.isNotEmpty()) md.update(suffixBytes)
                val digest = md.digest()
                val word = ((digest[byteOffset].toInt() and 0xFF) shl 24) or
                    ((digest[byteOffset + 1].toInt() and 0xFF) shl 16) or
                    ((digest[byteOffset + 2].toInt() and 0xFF) shl 8) or
                    (digest[byteOffset + 3].toInt() and 0xFF)
                val matched = if (mask != null) (word and mask) == 0 else (word ushr shift) == 0
                if (matched) return nonce
            }
            ""
        } catch (e: Exception) {
            Log.e("DiziPal", "--> Gate token hatası: ${e.message}")
            ""
        }
    }
}

// =====================================================================================
//  CLOUDFLARE BYPASS İÇİN GİZLİ WEBVIEW
// =====================================================================================
object BrowserFetcher {
    private const val TAG = "DiziPal"
    private const val BRIDGE = "PRBridge"
    private const val ORIGIN_TIMEOUT_MS = 45_000L

    class BrowserResponse(val status: Int, val body: String)

    @Volatile
    private var appContext: Context? = null

    private val main = Handler(Looper.getMainLooper())
    private val originLock = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<BrowserResponse>>()
    private val ids = AtomicLong()

    private var webView: WebView? = null
    private var pageWaiter: CompletableDeferred<Unit>? = null

    @Volatile
    private var readyOrigin: String? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private class Bridge {
        @JavascriptInterface
        fun done(id: String, status: Int, body: String) {
            pending.remove(id)?.complete(BrowserResponse(status, body))
        }
        @JavascriptInterface
        fun fail(id: String, message: String) {
            pending.remove(id)?.completeExceptionally(IOException("tarayıcı isteği başarısız: $message"))
        }
    }

    suspend fun fetch(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMs: Long = 30_000L,
    ): BrowserResponse {
        ensureOrigin(originOf(url))

        val id = "r${ids.incrementAndGet()}"
        val result = CompletableDeferred<BrowserResponse>()
        pending[id] = result

        val opts = JSONObject()
        opts.put("method", method)
        opts.put("credentials", "include")
        val h = JSONObject()
        headers.forEach { (k, v) -> if (k.lowercase() !in FORBIDDEN_HEADERS) h.put(k, v) }
        opts.put("headers", h)
        if (body != null) opts.put("body", body)

        val js = "(function(){fetch(" + JSONObject.quote(url) + "," + opts + ")" +
            ".then(function(r){return r.text().then(function(t){" + BRIDGE + ".done('" + id + "',r.status,t);});})" +
            ".catch(function(e){" + BRIDGE + ".fail('" + id + "',String(e));});})();"

        main.post {
            val wv = webView
            if (wv == null) pending.remove(id)?.completeExceptionally(IOException("tarayıcı hazır değil"))
            else wv.evaluateJavascript(js, null)
        }

        return try {
            withTimeout(timeoutMs) { result.await() }
        } catch (e: TimeoutCancellationException) {
            pending.remove(id)
            throw IOException("tarayıcı isteği zaman aşımı: $url")
        }
    }

    private suspend fun ensureOrigin(origin: String) {
        if (readyOrigin == origin) return
        originLock.withLock {
            if (readyOrigin == origin) return
            val context = appContext ?: throw IOException("BrowserFetcher.init() çağrılmadı")
            val waiter = CompletableDeferred<Unit>()
            main.post {
                try {
                    val wv = webView ?: createWebView(context).also { webView = it }
                    pageWaiter = waiter
                    wv.loadUrl("$origin/robots.txt")
                } catch (e: Throwable) {
                    waiter.completeExceptionally(IOException("WebView açılamadı: ${e.message}"))
                }
            }
            try {
                withTimeout(ORIGIN_TIMEOUT_MS) { waiter.await() }
            } catch (e: TimeoutCancellationException) {
                throw IOException("Site tarayıcıda da açılamadı (Cloudflare doğrulaması geçilemedi)")
            }
            readyOrigin = origin
            Log.d(TAG, "Tarayıcı kökeni hazır: $origin")
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun createWebView(context: Context): WebView {
        val wv = WebView(context)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.blockNetworkImage = true
        wv.addJavascriptInterface(Bridge(), BRIDGE)
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript("document.title") { title ->
                    val t = title ?: ""
                    val isChallenge = t.contains("Just a moment", true) ||
                        t.contains("Bir dakika", true) || t.contains("Attention Required", true)
                    if (!isChallenge) pageWaiter?.complete(Unit)
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                Log.w(TAG, "WebView işlemi kapandı; yeniden oluşturulacak")
                if (webView === view) {
                    webView = null
                    readyOrigin = null
                }
                pending.values.forEach { it.completeExceptionally(IOException("tarayıcı kapandı")) }
                pending.clear()
                try { view.destroy() } catch (_: Throwable) {}
                return true
            }
        }
        return wv
    }

    private fun originOf(url: String): String {
        val u = URI(url)
        val port = if (u.port == -1) "" else ":${u.port}"
        return "${u.scheme}://${u.host}$port"
    }

    private val FORBIDDEN_HEADERS = setOf(
        "user-agent", "referer", "origin", "cookie", "host",
        "accept-encoding", "connection", "content-length",
    )
}
