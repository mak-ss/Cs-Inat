package com.Blockades

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DiziPal Sağlayıcısı
 *
 * Site: https://dizipal2163.com (Dinamik)
 * İçerik: Popüler Yerli/Yabancı Diziler, Filmler, Netflix, Exxen, BluTV vb. platformlar
 * Oynatıcı: AES-CBC şifreli ajax-player-config çözücüsü ile doğrudan M3U8 ve altyazılar
 */
class DiziPalOrijinal : MainAPI() {

    override var mainUrl = "https://dizipal2163.com"
    override var name = "DiziPalOrijinal"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    override var sequentialMainPage = true

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    private val commonHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl.trimEnd('/')
        )

    private var isInitialized = false
    private var lastInitAttempt = 0L

    private suspend fun ensureInit() {
        if (isInitialized) return
        val now = System.currentTimeMillis()
        if (now - lastInitAttempt < 60_000L) return
        lastInitAttempt = now

        val domainSources = listOf(
            "https://gitlab.com/ulgenzade/ulgencs3/-/raw/master/domains.json",
            "https://codeberg.org/Ulgenzade/ulgencs3/raw/branch/master/domains.json"
        )
        for (sourceUrl in domainSources) {
            try {
                val config = app.get(sourceUrl, timeout = 5).text
                val json = JSONObject(config)
                isInitialized = true
                json.optString("dizipal")
                    .trim()
                    .trimEnd('/')
                    .takeIf { it.isNotBlank() && it.startsWith("http") }
                    ?.let { mainUrl = it }
                break
            } catch (_: Exception) { }
        }

        val probe = runCatching {
            app.get(
                mainUrl,
                headers = mapOf("User-Agent" to userAgent),
                allowRedirects = true,
                timeout = 5
            )
        }.getOrNull()

        if (probe != null && probe.code in 200..399) {
            extractOriginIfChanged(probe.url, mainUrl)?.let { mainUrl = it }
        } else {
            val match = Regex("""^(https?://[^0-9]+)(\d+)(\.[^/]+)$""").find(mainUrl)
            val currentNum = match?.groupValues?.getOrNull(2)?.toIntOrNull()
            if (match != null && currentNum != null) {
                val prefix = match.groupValues[1]
                val suffix = match.groupValues[3]
                for (offset in 1..10) {
                    val candidate = "$prefix${currentNum + offset}$suffix"
                    val check = runCatching {
                        app.get(
                            candidate,
                            headers = mapOf("User-Agent" to userAgent),
                            allowRedirects = true,
                            timeout = 5
                        )
                    }.getOrNull()
                    if (check != null && check.code == 200) {
                        mainUrl = originFromUrl(check.url, candidate)
                        break
                    }
                }
            }
        }
    }

    private fun extractOriginIfChanged(finalUrl: String, currentUrl: String): String? {
        return runCatching {
            val finalUri = URI(finalUrl)
            val currentUri = URI(currentUrl)
            val finalHost = finalUri.host
            val currentHost = currentUri.host
            if (!finalHost.isNullOrBlank() && !finalHost.equals(currentHost, ignoreCase = true)) {
                "${finalUri.scheme ?: "https"}://$finalHost"
            } else null
        }.getOrNull()
    }

    private fun originFromUrl(url: String, fallback: String): String {
        return runCatching {
            val uri = URI(url)
            val host = uri.host
            if (!host.isNullOrBlank()) "${uri.scheme ?: "https"}://$host" else fallback.trimEnd('/')
        }.getOrElse { fallback.trimEnd('/') }
    }

    override val mainPage = mainPageOf(
        "/" to "Son Eklenenler",
        "/bolumler" to "Son Bölümler",
        "/diziler" to "Diziler",
        "/filmler" to "Filmler",
        "/platform/netflix" to "Netflix",
        "/platform/exxen" to "Exxen",
        "/platform/blutv" to "BluTV",
        "/platform/disney-plus" to "Disney+",
        "/platform/prime-video" to "Amazon Prime",
        "/platform/tabii" to "Tabii",
        "/platform/gain" to "Gain"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureInit()
        return try {
            val targetUrl = if (request.data.startsWith("http")) request.data else "$mainUrl${request.data}"
            val doc = app.get(targetUrl, headers = commonHeaders).document
            val home = if (request.data.contains("/bolumler")) {
                val items = doc.select("div.episodes-list-grid a, div.latest-episodes-section a, a.episode-list-item")
                    .mapNotNull { it.toSonBolumler() }
                if (items.isEmpty()) {
                    doc.select("div.content-card, a.content-card, div.trending-item, a[href*='/dizi/'], a[href*='/film/']")
                        .mapNotNull { it.toDiziler() }
                } else items
            } else {
                doc.select("div.content-card, a.content-card, div.trending-item, div.content-grid > div, ul.content-grid > li, a[href*='/dizi/'], a[href*='/film/']")
                    .mapNotNull { it.toDiziler() }
            }.distinctBy { it.url }

            newHomePageResponse(HomePageList(request.name, home), hasNext = false)
        } catch (_: Exception) {
            newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
        }
    }

    private fun Element.toSonBolumler(): SearchResponse? {
        val name = selectFirst(".ep-title")?.text()?.trim()
            ?: selectFirst(".card-title")?.text()?.trim()
            ?: selectFirst("h3")?.text()?.trim()
            ?: return null
        val episode = selectFirst(".ep-info")?.text()?.trim()?.replace(". Sezon ", "x")?.replace(". Bölüm", "") ?: ""
        val title = if (episode.isNotBlank()) "$name $episode" else name

        val a = if (tagName() == "a") this else selectFirst("a") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val imgEl = selectFirst("img")
        val posterUrl = fixUrlNull(
            imgEl?.attr("data-src")?.ifBlank { imgEl.attr("src") }
                ?: imgEl?.attr("src")
        )

        val seriesUrl = href
            .replace(Regex("-\\d+-sezon-\\d+-bolum.*$"), "")
            .replace("/bolum/", "/dizi/")

        return newTvSeriesSearchResponse(title, seriesUrl, TvType.TvSeries) {
            this.posterUrl = posterUrl
        }
    }

    private fun Element.toDiziler(): SearchResponse? {
        val a = if (tagName() == "a") this else selectFirst("a") ?: return null
        val title = selectFirst("div.card-title")?.text()?.trim()
            ?: selectFirst("div.card-info h3")?.text()?.trim()
            ?: selectFirst("h3")?.text()?.trim()
            ?: selectFirst(".title")?.text()?.trim()
            ?: a.attr("title").takeIf { it.isNotBlank() }
            ?: a.text().trim().takeIf { it.isNotBlank() }
            ?: return null

        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = selectFirst("img")
        val posterUrl = fixUrlNull(
            img?.attr("data-src")?.ifBlank {
                img.attr("src").ifBlank { img.attr("data-original") }
            }
        )

        val isMovie = href.contains("/film/")
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
            }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        ensureInit()
        return try {
            val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
            val searchUrl = "$mainUrl/ajax-search?q=$encodedQuery"
            val responseRaw = app.get(
                searchUrl,
                headers = commonHeaders + mapOf(
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                    "X-Requested-With" to "XMLHttpRequest"
                ),
                referer = "$mainUrl/"
            )

            val jsonResponse = AppUtils.tryParseJson<DizipalSearchData>(responseRaw.text) ?: return emptyList()
            val searchResponses = mutableListOf<SearchResponse>()

            jsonResponse.results?.forEach { item ->
                val title = item.title?.takeIf { it.isNotBlank() } ?: return@forEach
                val url = fixUrlNull(item.url) ?: return@forEach
                val poster = fixUrlNull(item.poster)

                if (item.type.equals("Dizi", ignoreCase = true)) {
                    searchResponses.add(
                        newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                            this.posterUrl = poster
                            this.year = item.year
                        }
                    )
                } else {
                    searchResponses.add(
                        newMovieSearchResponse(title, url, TvType.Movie) {
                            this.posterUrl = poster
                            this.year = item.year
                        }
                    )
                }
            }

            searchResponses
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? = loadInternal(url, 0)

    private suspend fun loadInternal(url: String, depth: Int): LoadResponse? {
        if (depth > 2) return null
        ensureInit()
        return try {
            if (url.contains("/bolum/")) {
                val seriesUrl = url.replace("/bolum/", "/dizi/").replace(Regex("-\\d+-sezon.*"), "")
                if (seriesUrl != url) {
                    return loadInternal(seriesUrl, depth + 1)
                }
            }

            val doc = app.get(url, headers = commonHeaders).document
            val poster = fixUrlNull(doc.selectFirst("meta[property=og:image]")?.attr("content"))
            val year = doc.selectFirst("div.info-row:contains(Yıl) span.info-value")?.text()?.trim()?.toIntOrNull()
            val description = doc.selectFirst("p.series-description")?.text()?.trim()
            val tags = doc.select("div.info-row:contains(Kategoriler) span.info-value.categories a")
                .map { it.text().trim() }.filter { it.isNotBlank() }

            if (url.contains("/dizi/")) {
                val title = doc.selectFirst("h1.series-title, h1")?.text()?.trim() ?: return null

                val episodes = doc.select("div.detail-episode-item-wrap").mapNotNull { wrap ->
                    val anchor = wrap.selectFirst("a.detail-episode-item") ?: return@mapNotNull null
                    val epHref = fixUrlNull(anchor.attr("href")) ?: return@mapNotNull null
                    val epName = anchor.selectFirst("div.detail-episode-title")?.text()?.trim() ?: return@mapNotNull null

                    val subtitle = anchor.selectFirst("div.detail-episode-subtitle")?.text()?.trim().orEmpty()
                    val match = Regex("""(\d+)\.\s*[Ss]ezon\s*(\d+)\.\s*[Bb]ölüm""").find(subtitle)
                    val epSeason = match?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val epEpisode = match?.groupValues?.getOrNull(2)?.toIntOrNull()

                    val cleanEpTitle = epName
                        .replace(Regex("""^\s*\d+\.\s*Bölüm\s*[-–:]*\s*""", RegexOption.IGNORE_CASE), "")
                        .trim()
                    val finalName = cleanEpTitle.takeIf { it.isNotBlank() && !it.equals("Bölüm", ignoreCase = true) }
                    val imgEl = anchor.selectFirst("img")
                    val epThumb = fixUrlNull(imgEl?.attr("src")?.ifBlank { imgEl.attr("data-src") })

                    newEpisode(epHref) {
                        name = finalName
                        episode = epEpisode
                        season = epSeason
                        posterUrl = epThumb ?: poster
                    }
                }

                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = description
                    this.tags = tags
                }
            } else {
                val title = doc.selectFirst("h1.series-title, h1.movie-title, h1")?.text()?.trim()
                    ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" izle")?.trim()
                    ?: return null

                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = description
                    this.tags = tags
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureInit()
        return try {
            val getResponse = app.get(data, headers = commonHeaders)
            val doc = getResponse.document

            val videoContainer = doc.selectFirst("#videoContainer, [data-cfg]")
            val cfg = videoContainer?.attr("data-cfg")?.trim().orEmpty()

            var embedUrl: String? = null

            // 1. Yeni DiziPal AJAX + AES-CBC Şifre Çözücü
            if (cfg.isNotEmpty()) {
                val csrfToken = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim().orEmpty()
                val postHeaders = mutableMapOf(
                    "User-Agent" to userAgent,
                    "Referer" to data,
                    "Origin" to mainUrl.trimEnd('/'),
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "X-Requested-With" to "XMLHttpRequest"
                )
                if (csrfToken.isNotEmpty()) {
                    postHeaders["X-CSRF-TOKEN"] = csrfToken
                }
                val sessionCookies = getResponse.cookies

                try {
                    val ajaxRes = app.post(
                        "$mainUrl/ajax-player-config",
                        headers = postHeaders,
                        data = mapOf("cfg" to cfg),
                        cookies = sessionCookies,
                        referer = data
                    )
                    val resJson = JSONObject(ajaxRes.text)
                    if (resJson.optBoolean("success")) {
                        val enc = resJson.optJSONObject("enc")
                        if (enc != null) {
                            val k1 = Base64.decode(enc.getString("k1"), Base64.DEFAULT)
                            val k2 = Base64.decode(enc.getString("k2"), Base64.DEFAULT)
                            val iv = Base64.decode(enc.getString("iv"), Base64.DEFAULT)
                            val ct = Base64.decode(enc.getString("c"), Base64.DEFAULT)

                            val key = ByteArray(minOf(k1.size, k2.size)) { i ->
                                (k1[i].toInt() xor k2[i].toInt()).toByte()
                            }

                            val keySpec = SecretKeySpec(key, "AES")
                            val ivSpec = IvParameterSpec(iv)
                            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
                            val decryptedBytes = cipher.doFinal(ct)
                            embedUrl = String(decryptedBytes, Charsets.UTF_8).trim()
                        }
                        if (embedUrl.isNullOrEmpty()) {
                            embedUrl = resJson.optJSONObject("config")?.optString("v")?.takeIf { it.isNotBlank() }
                        }
                    }
                } catch (_: Exception) { }
            }

            // 2. Eski Format Fallback (Base64 JSON)
            if (embedUrl.isNullOrEmpty() && cfg.isNotEmpty()) {
                try {
                    val paddedToken = cfg + "=".repeat((4 - cfg.length % 4) % 4)
                    val decodedToken = String(Base64.decode(paddedToken, Base64.DEFAULT))
                    embedUrl = Regex(""""v"\s*:\s*"([^"]+)"""").find(decodedToken)?.groupValues?.getOrNull(1)?.replace("\\/", "/")
                } catch (_: Exception) { }
            }

            if (embedUrl.isNullOrEmpty()) return false
            val fixedEmbedUrl = fixUrl(embedUrl)

            // 3. Genel CloudStream Çıkarıcıları (Vidmoly, Sibnet vb.)
            val loaded = loadExtractor(fixedEmbedUrl, data, subtitleCallback, callback)
            if (loaded) return true

            val embedOrigin = Regex("""^(https?://[^/]+)""").find(fixedEmbedUrl)?.groupValues?.getOrNull(1)
                ?: mainUrl.trimEnd('/')

            // 4. Imagestoo API Çözücü
            if (fixedEmbedUrl.contains("imagestoo")) {
                val videoId = fixedEmbedUrl.trimEnd('/').substringAfterLast("/")
                val imagestooApiUrl = "https://imagestoo.com/player/index.php?data=$videoId&do=getVideo"

                try {
                    val apiResponse = app.post(
                        imagestooApiUrl,
                        referer = fixedEmbedUrl,
                        headers = mapOf(
                            "User-Agent" to userAgent,
                            "Referer" to fixedEmbedUrl,
                            "Origin" to embedOrigin,
                            "X-Requested-With" to "XMLHttpRequest",
                            "Accept" to "*/*"
                        )
                    )

                    val playerToken = apiResponse.cookies["fireplayer_player"]
                    val sessionCookie = if (!playerToken.isNullOrEmpty()) "fireplayer_player=$playerToken" else ""
                    val videoSourceRaw = Regex(""""securedLink"\s*:\s*"([^"]+)"""").find(apiResponse.text)?.groupValues?.getOrNull(1)

                    if (videoSourceRaw != null) {
                        val finalM3u8Url = fixUrl(videoSourceRaw.replace("\\/", "/"))
                        val linkHeaders = mutableMapOf(
                            "Referer" to fixedEmbedUrl,
                            "Origin" to embedOrigin,
                            "User-Agent" to userAgent
                        )
                        if (sessionCookie.isNotEmpty()) {
                            linkHeaders["Cookie"] = sessionCookie
                        }
                        callback(
                            newExtractorLink(
                                source = name,
                                name = "$name (Imagestoo)",
                                url = finalM3u8Url,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = fixedEmbedUrl
                                this.headers = linkHeaders
                                this.quality = Qualities.Unknown.value
                            }
                        )
                        return true
                    }
                } catch (_: Exception) { }
            }

            // 5. Standart Embed ve M3U8 Ayıklayıcı
            val embedSource = app.get(fixedEmbedUrl, referer = data, headers = mapOf("User-Agent" to userAgent)).text
            val m3u8Match = Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+\.m3u8.*?)["']""").find(embedSource)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(embedSource)
                ?: Regex("""v\s*:\s*["']([^"']+\.html.*?)["']""").find(embedSource)

            val extractedUrl = m3u8Match?.groupValues?.getOrNull(1) ?: m3u8Match?.value ?: return false

            val finalM3u8Url = if (extractedUrl.endsWith(".m3u8") || extractedUrl.contains(".m3u8")) {
                extractedUrl
            } else if (extractedUrl.contains(".html")) {
                val idMatch = Regex("""embed-([^.]+)\.html""").find(extractedUrl)?.groupValues?.getOrNull(1)
                if (idMatch != null) {
                    "https://s7.superadjacentsoddenly.xyz/hls2/01/00008/${idMatch}_,n,h,.urlset/master.m3u8"
                } else null
            } else {
                extractedUrl
            } ?: return false

            callback(
                newExtractorLink(
                    source = name,
                    name = "$name (Ana Sunucu)",
                    url = finalM3u8Url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = fixedEmbedUrl
                    this.headers = mapOf(
                        "Referer" to fixedEmbedUrl,
                        "Origin" to embedOrigin,
                        "User-Agent" to userAgent
                    )
                    this.quality = Qualities.Unknown.value
                }
            )

            // 6. Altyazılar (Tracks)
            val tracksBlockMatch = Regex("""tracks\s*:\s*\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL).find(embedSource)
            tracksBlockMatch?.groupValues?.getOrNull(1)?.let { tracksBlock ->
                Regex("""\{(.*?)\}""", RegexOption.DOT_MATCHES_ALL).findAll(tracksBlock).forEach { itemMatch ->
                    val itemStr = itemMatch.groupValues[1]
                    val fileUrl = Regex("""file\s*:\s*["']([^"']+)["']""").find(itemStr)?.groupValues?.getOrNull(1)
                    val label = Regex("""label\s*:\s*["']([^"']+)["']""").find(itemStr)?.groupValues?.getOrNull(1) ?: "Türkçe"
                    if (fileUrl != null && (fileUrl.endsWith(".vtt") || fileUrl.endsWith(".srt"))) {
                        subtitleCallback(
                            newSubtitleFile(
                                lang = label,
                                url = fixUrl(fileUrl)
                            )
                        )
                    }
                }
            }

            true
        } catch (_: Exception) {
            false
        }
    }
}
