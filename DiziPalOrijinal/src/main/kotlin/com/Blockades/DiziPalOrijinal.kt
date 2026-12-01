package com.Blockades

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DiziPalOrijinal : MainAPI() {
    override var mainUrl = "https://dizipal1829.com"
    override var name = "DiziPalOrijinal"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Movie,
        TvType.Anime
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "$mainUrl/"
    )

    // Posterlerin (cdnhipter.xyz) CloudStream'de boş görünmesini engeller
    override fun getImageHeaders(url: String): Map<String, String> {
        return mapOf(
            "Referer" to "$mainUrl/",
            "User-Agent" to userAgent
        )
    }

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Öne Çıkanlar & Trend",
        "$mainUrl/diziler" to "Diziler",
        "$mainUrl/filmler" to "Filmler",
        "$mainUrl/yeni-eklenen-bolumler" to "Yeni Eklenen Bölümler"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1) "${request.data}?page=$page" else request.data
        val response = app.get(url, headers = defaultHeaders)
        val rawHtml = response.text
        val document = response.document
        val items = mutableListOf<SearchResponse>()

        // Next.js kaçış karakterlerini temizle
        val cleanHtml = rawHtml
            .replace("\\\"", "\"")
            .replace("\\u0026", "&")
            .replace("\\/", "/")

        // 1. JSON Bloklarından Çekim (trendBy, epsBy, feat, katalog listeleri)
        // Örnek: {"t":"MobLand",...,"img":"https://images.cdnhipter.xyz/...","href":"/dizi/mobland-dizi-izle"}
        val cardBlockRegex = Regex("""\{[^{}]*?\"t\":\"([^\"]+)\"[^{}]*?\}""")
        cardBlockRegex.findAll(cleanHtml).forEach { match ->
            val block = match.value
            val title = Regex("""\"t\":\"([^\"]+)\"""").find(block)?.groupValues?.get(1) ?: return@forEach
            val href = Regex("""\"href\":\"(\/(?:dizi|film)\/[^\"]+)\"""").find(block)?.groupValues?.get(1) ?: return@forEach
            val img = Regex("""\"img\":\"(https?:[^\"]+)\"""").find(block)?.groupValues?.get(1)

            // Bölüm linkini dizi ana sayfasına dönüştür
            val normalizedHref = if (href.contains("-bolum")) {
                val slug = href.substringAfter("/dizi/").substringBefore("/")
                "/dizi/$slug-dizi-izle"
            } else {
                href
            }

            val fullUrl = fixUrl(normalizedHref)
            val poster = img?.substringBefore("#") // #wtop gibi fragment'ları temizle

            if (normalizedHref.contains("/dizi/")) {
                items.add(newTvSeriesSearchResponse(title, fullUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                })
            } else if (normalizedHref.contains("/film/")) {
                items.add(newMovieSearchResponse(title, fullUrl, TvType.Movie) {
                    this.posterUrl = poster
                })
            }
        }

        // 2. HTML Kartlarından Yedek Çekim
        document.select("a.pst, a.tc, a.fimg").forEach { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@forEach
            val title = el.attr("aria-label")
                .replace(Regex("""^\d+\.\s*sırada,\s*"""), "")
                .substringBefore(",").trim()
                .ifEmpty { el.selectFirst("span[style*='font-weight:700']")?.text()?.trim() }
                ?: return@forEach

            val imgEl = el.selectFirst("img")
            val poster = fixUrlNull(
                (imgEl?.attr("src")?.ifEmpty { imgEl.attr("data-dp-src") })?.substringBefore("#")
            )

            if (href.contains("/dizi/")) {
                items.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster })
            } else if (href.contains("/film/")) {
                items.add(newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster })
            }
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items.distinctBy { it.url },
                isHorizontalImages = false
            ),
            hasNext = page < 10 && items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val response = app.get("$mainUrl/arama-yap?s=$encoded", headers = defaultHeaders)
        val cleanHtml = response.text.replace("\\\"", "\"").replace("\\/", "/")
        val results = mutableListOf<SearchResponse>()

        val cardBlockRegex = Regex("""\{[^{}]*?\"t\":\"([^\"]+)\"[^{}]*?\}""")
        cardBlockRegex.findAll(cleanHtml).forEach { match ->
            val block = match.value
            val title = Regex("""\"t\":\"([^\"]+)\"""").find(block)?.groupValues?.get(1) ?: return@forEach
            val href = Regex("""\"href\":\"(\/(?:dizi|film)\/[^\"]+)\"""").find(block)?.groupValues?.get(1) ?: return@forEach
            val img = Regex("""\"img\":\"(https?:[^\"]+)\"""").find(block)?.groupValues?.get(1)?.substringBefore("#")

            val fullUrl = fixUrl(href)
            if (href.contains("/dizi/")) {
                results.add(newTvSeriesSearchResponse(title, fullUrl, TvType.TvSeries) { this.posterUrl = img })
            } else if (href.contains("/film/")) {
                results.add(newMovieSearchResponse(title, fullUrl, TvType.Movie) { this.posterUrl = img })
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val response = app.get(url, headers = defaultHeaders)
        val cleanHtml = response.text.replace("\\\"", "\"").replace("\\/", "/")
        val document = response.document

        val title = document.selectFirst("h1#ds-h, h1")?.text()?.trim() ?: return null
        val poster = fixUrlNull(
            document.selectFirst(".hc1 img")?.attr("src")
                ?: Regex("""\"mjPoster\":\"(https?:[^\"]+)\"""").find(cleanHtml)?.groupValues?.get(1)
                ?: Regex("""https:\/\/(?:file|images)\.cdnhipter\.xyz\/images\/[^\"]+poster[^\"]+""").find(cleanHtml)?.value
        )
        val description = document.selectFirst(".hc5 p")?.text()?.trim()
            ?: document.selectFirst("meta[name='description']")?.attr("content")

        val year = document.selectFirst(".hc2 span")?.text()?.trim()?.toIntOrNull()
        val scoreVal = document.selectFirst("a[href*='imdb.com'] span:nth-child(2)")?.text()?.trim()
        val tags = document.select("dl.abg a[href*='/kategori/']").map { it.text().trim() }
        val actors = document.select("dl.abg a[href*='/arama-yap?s=']").map { Actor(it.text().trim()) }

        if (url.contains("/dizi/")) {
            val episodes = mutableListOf<Episode>()

            // Next.js JSON içindeki "seasons" dizisini ayrıştır
            val seasonsMatch = Regex("""\"seasons\":(\[\{\"id\":.*?\}\]),\"(?:initialSeason|prev)\"""").find(cleanHtml)
            if (seasonsMatch != null) {
                val parsedSeasons = AppUtils.tryParseJson<List<DizipalSeason>>(seasonsMatch.groupValues[1])
                parsedSeasons?.forEach { season ->
                    season.episodes?.forEach { ep ->
                        episodes.add(
                            newEpisode(fixUrl(ep.href)) {
                                this.name = ep.title
                                this.season = season.no
                                this.episode = ep.n
                                this.runTime = ep.min
                            }
                        )
                    }
                }
            }

            // Yedek: JSON-LD içinden bölümleri al
            if (episodes.isEmpty()) {
                document.select("script[type='application/ld+json']").forEach { script ->
                    val data = script.data()
                    if (data.contains("\"TVSeries\"")) {
                        val tvSeries = AppUtils.tryParseJson<LdTvSeries>(data)
                        tvSeries?.containsSeason?.forEach { s ->
                            s.episode?.forEach { e ->
                                episodes.add(
                                    newEpisode(fixUrl(e.url)) {
                                        this.name = e.name
                                        this.season = s.seasonNumber
                                        this.episode = e.episodeNumber
                                        this.description = e.description
                                    }
                                )
                            }
                        }
                    }
                }
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.score = Score.from10(scoreVal)
                addActors(actors)
            }
        } else {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.score = Score.from10(scoreVal)
                addActors(actors)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = app.get(data, headers = defaultHeaders)
        val cleanHtml = response.text.replace("\\\"", "\"").replace("\\/", "/")

        var foundAny = false

        // 1. Önce doğrudan HTML içindeki şifreli 'enc' & 'k' verisini çözmeyi dene (Bot duvarı yoksa anında çalışır)
        val pageUrls = mutableListOf(data)
        Regex("""\"href\":\"(\/[^\"]+\?player=[a-f0-9]+)\"""").findAll(cleanHtml).forEach {
            pageUrls.add(fixUrl(it.groupValues[1]))
        }

        for (pageUrl in pageUrls.distinct()) {
            val pageHtml = if (pageUrl == data) cleanHtml
            else app.get(pageUrl, headers = defaultHeaders).text.replace("\\\"", "\"").replace("\\/", "/")

            val encMatch = Regex("""\"enc\":\{\"ciphertext\":\"([^\"]+)\",\"iv\":\"([^\"]+)\",\"salt\":\"([^\"]+)\"\},\"k\":\"([^\"]+)\"""").find(pageHtml)
            if (encMatch != null) {
                val (ciphertext, iv, salt, key) = encMatch.destructured
                val playerUrl = decryptCryptoJsAes(ciphertext, iv, salt, key)
                if (!playerUrl.isNullOrBlank()) {
                    loadExtractor(playerUrl, pageUrl, subtitleCallback, callback)
                    foundAny = true
                }
            }
        }

        // 2. Eğer "Doğrulama · DiziPAL" engeli nedeniyle enc bulunamadıysa WebViewResolver ile dplayer veya m3u8 yakala
        if (!foundAny || cleanHtml.contains("Doğrulama · DiziPAL")) {
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(dplayer\d+\.[a-z]+|nm\.php|\.m3u8)"""),
                additionalUrls = listOf(Regex("""nsub\.php""")),
                useOkhttp = false,
                timeout = 25_000L
            )

            val intercepted = app.get(
                url = data,
                headers = defaultHeaders,
                interceptor = resolver
            )

            val caughtUrl = intercepted.url
            if (caughtUrl.contains("dplayer")) {
                loadExtractor(caughtUrl, data, subtitleCallback, callback)
            } else if (caughtUrl.contains("nm.php") || caughtUrl.contains(".m3u8")) {
                M3u8Helper.generateM3u8(
                    source = "DiziPal",
                    streamUrl = caughtUrl,
                    referer = data,
                    headers = mapOf(
                        "Referer" to data,
                        "User-Agent" to userAgent
                    )
                ).forEach(callback)
            }
        }

        return true
    }

    private fun decryptCryptoJsAes(ciphertextB64: String, ivHex: String, saltHex: String, passphrase: String): String? {
        return try {
            val salt = saltHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val iv = ivHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val cipherBytes = android.util.Base64.decode(ciphertextB64, android.util.Base64.DEFAULT)

            val md5 = MessageDigest.getInstance("MD5")
            var derived = ByteArray(0)
            var block = ByteArray(0)
            while (derived.size < 32) {
                md5.reset()
                if (block.isNotEmpty()) md5.update(block)
                md5.update(passphrase.toByteArray(Charsets.UTF_8))
                md5.update(salt)
                block = md5.digest()
                derived += block
            }

            val secretKey = SecretKeySpec(derived.copyOfRange(0, 32), "AES")
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(iv))

            val decrypted = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            Regex("""https?:\/\/[^\s\"']+""").find(decrypted)?.value ?: decrypted.trim('"')
        } catch (e: Exception) {
            null
        }
    }

    data class DizipalSeason(
        @JsonProperty("no") val no: Int,
        @JsonProperty("episodes") val episodes: List<DizipalEpisode>?
    )

    data class DizipalEpisode(
        @JsonProperty("n") val n: Int,
        @JsonProperty("title") val title: String?,
        @JsonProperty("href") val href: String,
        @JsonProperty("min") val min: Int?
    )

    data class LdTvSeries(
        @JsonProperty("containsSeason") val containsSeason: List<LdSeason>?
    )

    data class LdSeason(
        @JsonProperty("seasonNumber") val seasonNumber: Int,
        @JsonProperty("episode") val episode: List<LdEpisode>?
    )

    data class LdEpisode(
        @JsonProperty("name") val name: String?,
        @JsonProperty("description") val description: String?,
        @JsonProperty("url") val url: String,
        @JsonProperty("episodeNumber") val episodeNumber: Int
    )
}
