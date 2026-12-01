package com.Blockades
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import java.net.URLEncoder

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

    override val mainPage = mainPageOf(
        "$mainUrl/diziler" to "Son Eklenen Diziler",
        "$mainUrl/filmler" to "Son Eklenen Filmler",
        "$mainUrl/yeni-eklenen-bolumler" to "Yeni Eklenen Bölümler",
        "$mainUrl/diziler/kategori/aksiyon" to "Aksiyon Dizileri",
        "$mainUrl/diziler/kategori/bilim-kurgu-fantazi" to "Bilim Kurgu & Fantazi"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1) "${request.data}?page=$page" else request.data
        val document = app.get(url).document
        val items = mutableListOf<SearchResponse>()

        // HTML içerisindeki afiş kartlarını (a.tc, a.pst, a.fimg) ayrıştır
        document.select("a.tc, a.pst, a.fimg, .ec a.ecl").forEach { element ->
            val href = fixUrlNull(element.attr("href")) ?: return@forEach
            val title = element.attr("aria-label").substringBefore(",").trim()
                .ifEmpty { element.selectFirst("span[style*='font-weight:700']")?.text()?.trim() }
                ?: return@forEach

            val imgEl = element.parent()?.selectFirst("img") ?: element.selectFirst("img")
            val posterUrl = fixUrlNull(imgEl?.attr("src") ?: imgEl?.attr("data-dp-src"))

            val isSeries = href.contains("/dizi/")
            if (isSeries) {
                items.add(
                    newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                        this.posterUrl = posterUrl
                    }
                )
            } else if (href.contains("/film/")) {
                items.add(
                    newMovieSearchResponse(title, href, TvType.Movie) {
                        this.posterUrl = posterUrl
                    }
                )
            }
        }

        // Eğer ana sayfa ise Next.js script verisinden "trendBy" veya "epsBy" verilerini yedek olarak çek
        if (items.isEmpty()) {
            val html = document.html()
            val regex = Regex("""\"t\":\"([^\"]+)\",\"href\":\"(\/(?:dizi|film)\/[^\"]+)\",\"img\":\"([^\"]+)\"""")
            regex.findAll(html).forEach { match ->
                val (t, h, img) = match.destructured
                val fullHref = fixUrl(h)
                if (h.contains("/dizi/")) {
                    items.add(newTvSeriesSearchResponse(t, fullHref, TvType.TvSeries) { this.posterUrl = img })
                } else {
                    items.add(newMovieSearchResponse(t, fullHref, TvType.Movie) { this.posterUrl = img })
                }
            }
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items.distinctBy { it.url },
                isHorizontalImages = false
            ),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "$mainUrl/arama-yap?s=$encodedQuery"
        val document = app.get(searchUrl).document
        val results = mutableListOf<SearchResponse>()

        document.select("a.tc, a.pst, a[href*='-dizi-izle'], a[href*='-film-izle']").forEach { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@forEach
            val title = el.attr("aria-label").substringBefore(",").trim()
                .ifEmpty { el.text().trim() }
            if (title.isBlank()) return@forEach

            val poster = fixUrlNull(el.selectFirst("img")?.attr("src"))
            val type = if (href.contains("/dizi/")) TvType.TvSeries else TvType.Movie

            results.add(
                newMovieSearchResponse(title, href, type) {
                    this.posterUrl = poster
                }
            )
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val html = document.html()

        val title = document.selectFirst("h1#ds-h, h1")?.text()?.trim() ?: return null
        val poster = fixUrlNull(document.selectFirst(".hc1 img, meta[property='og:image']")?.attr("src")
            ?: document.selectFirst("meta[property='og:image']")?.attr("content"))
        val description = document.selectFirst(".hc5 p, meta[name='description']")?.text()?.trim()
            ?: document.selectFirst("meta[name='description']")?.attr("content")

        val year = document.selectFirst(".hc2 span")?.text()?.trim()?.toIntOrNull()
        val rating = document.selectFirst("a[href*='imdb.com'] span:nth-child(2)")?.text()?.toRatingInt()
        val tags = document.select("dl.abg a[href*='/kategori/']").map { it.text().trim() }

        val actors = document.select("dl.abg a[href*='/oyuncu/'], dl.abg a[href*='/arama-yap?s=']").map {
            Actor(it.text().trim())
        }

        val recommendations = document.select("section[aria-labelledby='ds-ben'] a.tc").mapNotNull { el ->
            val recHref = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
            val recTitle = el.attr("aria-label").ifEmpty { el.text() }.trim()
            val recPoster = fixUrlNull(el.selectFirst("img")?.attr("src"))
            newTvSeriesSearchResponse(recTitle, recHref, TvType.TvSeries) {
                this.posterUrl = recPoster
            }
        }

        if (url.contains("/dizi/")) {
            val episodes = mutableListOf<Episode>()

            // Next.js JSON payload içerisinden sezon ve bölüm listesini ayıkla
            // Yapı: "seasons":[{"id":...,"no":1,"label":"1. sezon",...,"episodes":[{"id":...,"n":1,"title":"...","date":"...","href":"..."}]}]
            val seasonsJsonRegex = Regex("""\"seasons\":(\[\{.*?\}\]),\"(?:prev|initialSeason)\"""")
            val match = seasonsJsonRegex.find(html)

            if (match != null) {
                val seasonsJson = match.groupValues[1].replace("\\\"", "\"")
                val parsedSeasons = AppUtils.tryParseJson<List<DizipalSeason>>(seasonsJson)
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

            // Yedek yöntem: JSON-LD (application/ld+json) içerisinden bölümleri çek
            if (episodes.isEmpty()) {
                document.select("script[type='application/ld+json']").forEach { script ->
                    val jsonText = script.data()
                    if (jsonText.contains("\"TVSeries\"")) {
                        val tvSeries = AppUtils.tryParseJson<LdTvSeries>(jsonText)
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
                this.rating = rating
                addActors(actors)
                this.recommendations = recommendations
            }
        } else {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.rating = rating
                addActors(actors)
                this.recommendations = recommendations
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = app.get(data)
        val html = response.text

        // 1. Sayfadaki tüm kaynak seçeneklerini (Dublaj / Altyazı) tespit et
        // Örn: ?player=ccd462c67e640b5cc3fc1df666df49f9
        val playerLinks = mutableListOf(data)
        val altSourceRegex = Regex("""\"href\":\"(\/dizi\/[^\"]+\?player=[a-f0-9]+)\"""")
        altSourceRegex.findAll(html).forEach {
            playerLinks.add(fixUrl(it.groupValues[1]))
        }

        for (pageUrl in playerLinks.distinct()) {
            val pageHtml = if (pageUrl == data) html else app.get(pageUrl).text

            // Şifreli player verisini (enc & k) yakala
            // Not: Site CryptoJS AES (ciphertext, iv, salt) ve 'k' anahtarı ile iframe URL'sini çözüyor.
            val encRegex = Regex("""\"enc\":\{\"ciphertext\":\"([^\"]+)\",\"iv\":\"([^\"]+)\",\"salt\":\"([^\"]+)\"\},\"k\":\"([^\"]+)\"""")
            val encMatch = encRegex.find(pageHtml)

            if (encMatch != null) {
                val (ciphertext, iv, salt, key) = encMatch.destructured
                val decryptedUrl = decryptDizipalPlayer(ciphertext, iv, salt, key)
                if (!decryptedUrl.isNullOrBlank()) {
                    loadExtractor(decryptedUrl, pageUrl, subtitleCallback, callback)
                }
            }

            // Doğrudan iframe src varsa onu da dene
            val iframeSrc = Jsoup.parse(pageHtml).selectFirst("iframe[data-player-frame]")?.attr("src")
            if (!iframeSrc.isNullOrBlank()) {
                loadExtractor(fixUrl(iframeSrc), pageUrl, subtitleCallback, callback)
            }
        }

        return true
    }

    /**
     * Next.js player objesindeki OpenSSL/CryptoJS AES şifreli iframe bağlantısını çözer.
     */
    private fun decryptDizipalPlayer(ciphertextB64: String, ivHex: String, saltHex: String, passphrase: String): String? {
        return try {
            val salt = saltHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val iv = ivHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val cipherBytes = android.util.Base64.decode(ciphertextB64, android.util.Base64.DEFAULT)

            // EVP_BytesToKey (MD5) ile 32-byte Key türetme
            val md5 = java.security.MessageDigest.getInstance("MD5")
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

            val secretKey = javax.crypto.spec.SecretKeySpec(derived.copyOfRange(0, 32), "AES")
            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey, javax.crypto.spec.IvParameterSpec(iv))

            val decrypted = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            // Çözülen metin doğrudan URL veya JSON içinde URL olabilir
            Regex("""https?:\/\/[^\s\"']+""").find(decrypted)?.value ?: decrypted.trim('"')
        } catch (e: Exception) {
            null
        }
    }

    // --- Veri Modelleri ---
    data class DizipalSeason(
        @JsonProperty("no") val no: Int,
        @JsonProperty("label") val label: String?,
        @JsonProperty("episodes") val episodes: List<DizipalEpisode>?
    )

    data class DizipalEpisode(
        @JsonProperty("n") val n: Int,
        @JsonProperty("title") val title: String?,
        @JsonProperty("href") val href: String,
        @JsonProperty("min") val min: Int?,
        @JsonProperty("dub") val dub: Boolean?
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
