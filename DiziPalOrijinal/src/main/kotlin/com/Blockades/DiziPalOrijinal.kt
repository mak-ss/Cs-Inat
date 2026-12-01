// ! Bu araç @keyiflerolsun tarafından | @KekikAkademi için yazılmıştır.

package com.Blockades

import android.util.Log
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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

class DiziPalOrijinal : MainAPI() {
    override var mainUrl              = "https://dizipal1600.com"
    override var name                 = "DiziPal Orijinal"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override val supportedTypes       = setOf(TvType.TvSeries, TvType.Movie)

    override var sequentialMainPage            = false
    override var sequentialMainPageDelay       = 150L
    override var sequentialMainPageScrollDelay = 150L

    private val interceptor by lazy { TarayiciGetir.Yakalayici() }

    override val mainPage = mainPageOf(
        "${mainUrl}/yabanci-dizi-izle"          to "Diziler",
        "${mainUrl}/film-izle"                   to "Filmler",
        "${mainUrl}/yeni-eklenen-dizi-bolumler"  to "Yeni Bölümler",
        "${mainUrl}/kesfet"                      to "Keşfet",
        "${mainUrl}/platform-bolumler"           to "Platformlar",
        "${mainUrl}/trendler"                    to "Trendler"
    )

    // ===================================================================
    //  ANA SAYFA
    // ===================================================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1) {
            if (request.data.contains("?")) "${request.data}&page=$page" else "${request.data}?page=$page"
        } else {
            request.data
        }

        val document = EngelAsici.http.get(
            url, timeout = 10000, interceptor = interceptor, headers = getHeaders(mainUrl)
        ).document

        val home = mutableListOf<SearchResponse>()

        document.select("a.tc").forEach { element ->
            element.toCardSearchResult()?.let { res ->
                if (home.none { it.url == res.url }) home.add(res)
            }
        }

        document.select("a.ecl").forEach { element ->
            element.toEpisodeSearchResult()?.let { res ->
                if (home.none { it.url == res.url }) home.add(res)
            }
        }

        if (home.isEmpty()) {
            document.select("a[href*='/series/'], a[href*='/movies/'], a[href*='/bolum/']").forEach { element ->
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
            ?: this.select("span").lastOrNull()?.selectFirst("span")?.text()?.trim()
            ?: this.attr("aria-label").substringBefore(",").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val imgEl = this.selectFirst("img")
        val posterUrl = fixUrlNull(
            imgEl?.attr("src")?.ifEmpty { null } ?: imgEl?.attr("data-src")
        )

        return when {
            href.contains("/series/") ->
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
            href.contains("/movies/") ->
                newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
            href.contains("/bolum/") ->
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
            else -> null
        }
    }

    private fun Element.toEpisodeSearchResult(): SearchResponse? {
        val href = fixUrlNull(this.attr("href")) ?: return null
        if (!href.contains("/bolum/")) return null

        val label = this.attr("aria-label")
        val title = label.substringBefore(",").trim().takeIf { it.isNotEmpty() }
            ?: this.selectFirst("span.tn")?.text()?.trim()
            ?: return null

        val imgEl = this.parent()?.selectFirst("img") ?: this.selectFirst("img")
        val posterUrl = fixUrlNull(
            imgEl?.attr("src")?.ifEmpty { null } ?: imgEl?.attr("data-src")
        )

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
    }

    private fun SearchItem.toPostSearchResult(): SearchResponse {
        val title     = this.title
        val href      = if (this.slug.startsWith("http")) this.slug else "${mainUrl}/${this.slug}"
        val posterUrl = this.poster

        return if (this.type.equals("series", ignoreCase = true) || href.contains("/series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
        }
    }

    // ===================================================================
    //  ARAMA
    // ===================================================================
    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val jsonPayload = jacksonObjectMapper().writeValueAsString(
                mapOf("action" to "searchContent", "params" to listOf(query))
            )
            val responseRaw = EngelAsici.http.post(
                "${mainUrl}/api/mj",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json, text/plain, */*",
                    "Referer" to "${mainUrl}/",
                    "Origin" to mainUrl
                ),
                requestBody = jsonPayload.toRequestBody("application/json; charset=utf-8".toMediaType())
            )

            val mapper = jacksonObjectMapper()
            val rootNode = mapper.readTree(responseRaw.text)
            val resultArrayNode = rootNode.get("result")

            if (resultArrayNode == null || !resultArrayNode.isArray) return emptyList()

            val searchItems: List<SearchItem> = mapper.readValue(resultArrayNode.traverse())
            searchItems.map { it.toPostSearchResult() }
        } catch (e: Exception) {
            Log.e("DiziPal", "Arama Hatası: ${e.message}")
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ===================================================================
    //  LOAD (Dizi / Film detayları)
    // ===================================================================
    override suspend fun load(url: String): LoadResponse? {
        Log.d("DiziPal", "--> load() URL: $url")
        val document = EngelAsici.http.get(url, interceptor = interceptor, headers = getHeaders(mainUrl)).document
        val html = document.html()

        val isSeries = url.contains("/series/") || url.contains("/bolum/")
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

        if (isSeries) {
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
                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = epObj.optString("name", "${eIdx + 1}. Bölüm")
                                this.season = sNum
                                this.episode = epObj.optInt("episodeNumber", eIdx + 1)
                                this.description = epObj.optString("description").takeIf { it.isNotBlank() }
                            }
                        )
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
                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = epObj.optString("name", "${eIdx + 1}. Bölüm")
                                this.season = sNum
                                this.episode = epObj.optInt("episodeNumber", eIdx + 1)
                                this.description = epObj.optString("description").takeIf { it.isNotBlank() }
                            }
                        )
                    }
                }
            }

            if (episodes.isEmpty()) {
                document.select("a[href*='/bolum/']").forEach { link ->
                    val epHref = fixUrlNull(link.attr("href")) ?: return@forEach
                    val text = link.text().trim()
                    val label = link.attr("aria-label")
                    val sNum = Regex("""(\d+)\.\s*Sezon""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""(\d+)x\d+""").find(epHref)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""(\d+)\.\s*Sezon""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                    val eNum = Regex("""(\d+)\.\s*Bölüm""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""\d+x(\d+)""").find(epHref)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""(\d+)\.\s*Bölüm""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                    val epName = link.selectFirst("h2, span.tn, span.tt")?.text()?.trim()
                        ?: label.substringBefore(",").trim().takeIf { it.isNotEmpty() }
                        ?: text.ifEmpty { "Bölüm" }

                    if (episodes.none { it.data == epHref }) {
                        episodes.add(
                            newEpisode(epHref) {
                                this.name = epName
                                this.season = sNum
                                this.episode = eNum
                            }
                        )
                    }
                }
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year      = year
                this.plot      = plot
            }
        } else {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.year      = year
                this.plot      = plot
            }
        }
    }

    private fun extractJsonLd(html: String, targetType: String): JSONObject? {
        val typeRegex = Regex(""""@type"\s*:\s*"$targetType"""")
        val match = typeRegex.find(html) ?: return null
        val pos = match.range.first

        var start = pos
        while (start > 0 && html[start] != '{') start--
        if (start < 0) return null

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

        return try {
            JSONObject(html.substring(start, end))
        } catch (e: Exception) {
            null
        }
    }

    // ===================================================================
    //  LOAD LINKS — 3 AŞAMALI
    //  1) Bölüm sayfasında NP_CONFIG ara
    //  2) Bölüm sayfasında iframe ara → oynatıcı → NP_CONFIG
    //  3) WebView ile iframe'i yakala → oynatıcı → NP_CONFIG
    // ===================================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("DiziPal", "--> loadLinks ÇAĞRILDI. URL: $data")

        // 1. Bölüm sayfasını al
        val response = EngelAsici.http.get(data, interceptor = interceptor, headers = getHeaders(mainUrl))
        val html = response.text

        Log.d("DiziPal", "Bölüm HTML uzunluğu: ${html.length}")
        Log.d("DiziPal", "Bölüm HTML'de NP_CONFIG var mı: ${html.contains("NP_CONFIG")}")
        Log.d("DiziPal", "Bölüm HTML'de iframe var mı: ${html.contains("<iframe")}")

        // 2. Doğrudan NP_CONFIG var mı?
        var config = extractNpConfig(html)
        var playerHtml: String? = null

        if (config == null) {
            // 3. Bölüm sayfasında iframe ara
            val doc = Jsoup.parse(html)
            var iframeSrc = doc.selectFirst("iframe")?.attr("src")
                ?: doc.selectFirst("iframe[data-src]")?.attr("data-src")

            // 4. iframe yoksa WebView ile yakala
            if (iframeSrc.isNullOrBlank()) {
                Log.e("DiziPal", "--> Bölüm sayfasında iframe yok! WebView ile deneniyor...")
                iframeSrc = try {
                    WebViewIframeYakalayici.yakala(data)
                } catch (e: Exception) {
                    Log.e("DiziPal", "WebView hatası: ${e.message}")
                    null
                }
            }

            if (iframeSrc.isNullOrBlank()) {
                Log.e("DiziPal", "--> WebView de iframe bulamadı! Legacy deneniyor...")
                return loadLinksLegacy(html, data, subtitleCallback, callback)
            }

            var playerUrl = iframeSrc
            if (playerUrl.startsWith("//")) playerUrl = "https:$playerUrl"
            else if (playerUrl.startsWith("://")) playerUrl = "https$playerUrl"
            else if (!playerUrl.startsWith("http")) playerUrl = "https://$playerUrl"

            Log.d("DiziPal", "--> Iframe/Oynatıcı URL: $playerUrl")

            // 5. Oynatıcı sayfasını al
            val playerResponse = EngelAsici.http.get(
                playerUrl,
                interceptor = interceptor,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
                    "Referer" to data,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
            )
            playerHtml = playerResponse.text
            Log.d("DiziPal", "Oynatıcı HTML uzunluğu: ${playerHtml.length}")
            Log.d("DiziPal", "Oynatıcı HTML'de NP_CONFIG var mı: ${playerHtml.contains("NP_CONFIG")}")

            config = extractNpConfig(playerHtml)

            if (config == null) {
                Log.e("DiziPal", "--> Oynatıcı sayfasında da NP_CONFIG yok! HTML başı: ${playerHtml.take(300)}")
                return false
            }
        }

        // 6. Altyazılar
        config.optJSONArray("subtitles")?.let { subs ->
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val subUrl = sub.optString("url")
                val label = sub.optString("label", sub.optString("lang", "Altyazı"))
                if (subUrl.isNotBlank()) {
                    Log.d("DiziPal", "--> Altyazı: $label → $subUrl")
                    subtitleCallback(SubtitleFile(label, subUrl))
                }
            }
        }

        // 7. Video kaynakları
        val sources = config.optJSONArray("sources")
        if (sources == null || sources.length() == 0) {
            Log.e("DiziPal", "--> sources boş!")
            return false
        }

        var found = false
        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val master = src.optString("master")
            val title = src.optString("title", "Orijinal")
            if (master.isBlank()) continue

            Log.d("DiziPal", "--> Kaynak: $title → $master")

            callback(
                newExtractorLink(
                    source = this.name,
                    name = title,
                    url = master,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "https://four.dplayer82.site/"
                    this.quality = 1080
                    this.headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
                        "Referer" to "https://four.dplayer82.site/",
                        "Origin" to "https://four.dplayer82.site"
                    )
                }
            )
            found = true
        }

        return found
    }

    /** window.NP_CONFIG = { ... }; içindeki JSON objesini süslü parantez eşleşmesiyle çıkarır */
    private fun extractNpConfig(html: String): JSONObject? {
        val markers = listOf("window.NP_CONFIG", "window[\"NP_CONFIG\"]", "NP_CONFIG")
        var start = -1
        for (m in markers) {
            val idx = html.indexOf(m)
            if (idx != -1) { start = idx; break }
        }
        if (start == -1) return null

        val braceStart = html.indexOf('{', start)
        if (braceStart == -1) return null

        var depth = 0
        var end = -1
        for (i in braceStart until html.length) {
            when (html[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) { end = i + 1; break }
                }
            }
        }
        if (end == -1) return null

        return try {
            JSONObject(html.substring(braceStart, end))
        } catch (e: Exception) {
            Log.e("DiziPal", "NP_CONFIG parse hatası: ${e.message}")
            null
        }
    }

    // ===================================================================
    //  ESKİ YÖNTEM (Fallback)
    // ===================================================================
    private suspend fun loadLinksLegacy(
        html: String,
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ctMatch   = Regex("""\\*"ciphertext\\*"\s*:\s*\\*"([^\\"]+)\\*"""").find(html)?.groupValues?.get(1)
        val ivMatch   = Regex("""\\*"iv\\*"\s*:\s*\\*"([^\\"]+)\\*"""").find(html)?.groupValues?.get(1)
        val saltMatch = Regex("""\\*"salt\\*"\s*:\s*\\*"([^\\"]+)\\*"""").find(html)?.groupValues?.get(1)
        val keyMatch  = Regex("""\\*"k\\*"\s*:\s*\\*"([A-Za-z0-9]{40,})\\*"""").find(html)?.groupValues?.get(1)

        val defaultPassphrase = "3hPn4uCjTVtfYWcjIcoJQ4cL1WWk1qxXI39egLYOmNv6IblA7eKJz68uU3eLzux1biZLCms0quEjTYniGv5z1JcKbNIsDQFSeIZOBZJz4is6pD7UyWDggWWzTLBQbHcQFpBQdClnuQaMNUHtLHTpzCvZy33p6I7wFBvL4fnXBYH84aUIyWGTRvM2G5cfoNf4705tO2kv"
        val passphrase = keyMatch ?: defaultPassphrase

        var iframeUrl = if (ctMatch != null && ivMatch != null && saltMatch != null) {
            decryptDizipalParams(ctMatch, ivMatch, saltMatch, passphrase)
        } else {
            val doc = Jsoup.parse(html)
            val encryptedText = doc.selectFirst("div[data-rm-k=true]")?.text() ?: ""
            if (encryptedText.isNotEmpty()) decryptDizipalData(encryptedText)
            else doc.selectFirst("iframe")?.attr("src") ?: ""
        }

        if (iframeUrl.isNotEmpty()) {
            if (iframeUrl.startsWith("//")) iframeUrl = "https:$iframeUrl"
            else if (iframeUrl.startsWith("://")) iframeUrl = "https$iframeUrl"
            else if (!iframeUrl.startsWith("http")) iframeUrl = "https://$iframeUrl"

            Log.d("DiziPal", "--> Legacy iframe URL: $iframeUrl")
            DiziPalOrijinalPlayer().getUrl(
                url = iframeUrl,
                referer = data,
                subtitleCallback = subtitleCallback,
                callback = callback
            )
            return true
        }

        Log.e("DiziPal", "--> Legacy yöntem de başarısız!")
        return false
    }

    private fun String.decodeHex(): ByteArray {
        check(length % 2 == 0) { "Hex string çift uzunlukta olmalıdır" }
        return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun decryptDizipalParams(ctHexOrB64: String, ivHex: String, saltHex: String, passphrase: String): String {
        return try {
            val salt = saltHex.decodeHex()
            val iv = ivHex.decodeHex()
            val ciphertext = android.util.Base64.decode(ctHexOrB64, android.util.Base64.DEFAULT)

            val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            val spec = javax.crypto.spec.PBEKeySpec(passphrase.toCharArray(), salt, 999, 256)
            val secretKey = factory.generateSecret(spec)
            val secret = javax.crypto.spec.SecretKeySpec(secretKey.encoded, "AES")

            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secret, javax.crypto.spec.IvParameterSpec(iv))

            var finalUrl = String(cipher.doFinal(ciphertext), Charsets.UTF_8).replace("\\/", "/")
            if (finalUrl.startsWith("//")) finalUrl = "https:$finalUrl"
            else if (finalUrl.startsWith("://")) finalUrl = "https$finalUrl"
            else if (!finalUrl.startsWith("http")) finalUrl = "https://$finalUrl"
            finalUrl
        } catch (e: Exception) {
            Log.e("DiziPal", "--> Decryption Hatası: ${e.message}")
            ""
        }
    }

    private fun decryptDizipalData(rawJsonText: String): String {
        return try {
            val passphrase = "3hPn4uCjTVtfYWcjIcoJQ4cL1WWk1qxXI39egLYOmNv6IblA7eKJz68uU3eLzux1biZLCms0quEjTYniGv5z1JcKbNIsDQFSeIZOBZJz4is6pD7UyWDggWWzTLBQbHcQFpBQdClnuQaMNUHtLHTpzCvZy33p6I7wFBvL4fnXBYH84aUIyWGTRvM2G5cfoNf4705tO2kv"

            val ctMatch = """"ciphertext"\s*:\s*"([^"]+)"""".toRegex().find(rawJsonText)?.groupValues?.get(1) ?: return ""
            val ivMatch = """"iv"\s*:\s*"([^"]+)"""".toRegex().find(rawJsonText)?.groupValues?.get(1) ?: return ""
            val saltMatch = """"salt"\s*:\s*"([^"]+)"""".toRegex().find(rawJsonText)?.groupValues?.get(1) ?: return ""

            val salt = saltMatch.decodeHex()
            val iv = ivMatch.decodeHex()
            val ciphertext = android.util.Base64.decode(ctMatch, android.util.Base64.DEFAULT)

            val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            val spec = javax.crypto.spec.PBEKeySpec(passphrase.toCharArray(), salt, 999, 256)
            val secretKey = factory.generateSecret(spec)
            val secret = javax.crypto.spec.SecretKeySpec(secretKey.encoded, "AES")

            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secret, javax.crypto.spec.IvParameterSpec(iv))

            var finalUrl = String(cipher.doFinal(ciphertext), Charsets.UTF_8).replace("\\/", "/")
            if (finalUrl.startsWith("://")) finalUrl = "https$finalUrl"
            else if (finalUrl.startsWith("//")) finalUrl = "https:$finalUrl"
            else if (!finalUrl.startsWith("http")) finalUrl = "https://$finalUrl"
            finalUrl
        } catch (e: Exception) {
            Log.e("DiziPal", "--> Legacy decrypt hatası: ${e.message}")
            ""
        }
    }

    private fun getHeaders(baseUrl: String): Map<String, String> {
        return mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8",
            "Referer" to baseUrl
        )
    }
}
