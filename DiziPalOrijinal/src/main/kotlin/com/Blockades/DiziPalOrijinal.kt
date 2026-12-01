package com.Blockades

import android.util.Log
import android.webkit.CookieManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DiziPalOrijinal : MainAPI() {
    override var mainUrl              = "https://dizipal2163.com"
    override var name                 = "DiziPalOrijinal"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override val supportedTypes       = setOf(TvType.TvSeries, TvType.Movie)

    override var sequentialMainPage = true

    override val mainPage = mainPageOf(
        "${mainUrl}/bolumler"                 to "Son Bölümler",
        "${mainUrl}/diziler"                  to "Yeni Diziler",
        "${mainUrl}/filmler"                  to "Yeni Filmler",
        "${mainUrl}/trend"                    to "Trend",
        "${mainUrl}/anime"                    to "Anime",
        "${mainUrl}/platform/netflix"         to "Netflix",
        "${mainUrl}/platform/exxen"           to "Exxen",
        "${mainUrl}/platform/blutv"           to "BluTV",
        "${mainUrl}/platform/disney-plus"     to "Disney+",
        "${mainUrl}/platform/prime-video"     to "Prime Video",
        "${mainUrl}/platform/max"             to "Max",
        "${mainUrl}/platform/gain"            to "Gain",
        "${mainUrl}/platform/paramount-plus"  to "Paramount+",
        "${mainUrl}/platform/tabii"           to "tabii",
        "${mainUrl}/kategori/bilim-kurgu"     to "Bilim-Kurgu",
        "${mainUrl}/kategori/komedi"          to "Komedi",
        "${mainUrl}/kategori/belgesel"        to "Belgesel",
    )

    private var dogrulamaCerezleri: Map<String, String> = emptyMap()
    private var sonDogrulama       = 0L
    private var dogrulamaBasarili  = false
    private val dogrulamaKilidi    = Mutex()

    // ---------------------------------------------------------------------
    // Engel / challenge sayfası tespiti
    // ---------------------------------------------------------------------
    private fun Document.engelSayfasi(): Boolean {
        val baslik = this.title()
        val bodyText = this.body()?.text().orEmpty()

        return this.selectFirst("meta[name=_bc]") != null ||
               baslik.startsWith("Doğrulama") ||
               baslik.contains("Just a moment", ignoreCase = true) ||
               baslik.contains("Bir dakika", ignoreCase = true) ||
               baslik.contains("Attention Required", ignoreCase = true) ||
               baslik.contains("Cloudflare", ignoreCase = true) ||
               this.selectFirst(
                   "#challenge-running, #cf-wrapper, #cf-challenge-running, " +
                   "script[src*='challenge-platform'], script[src*='/cdn-cgi/']"
               ) != null ||
               bodyText.contains("Doğrulama gerekli", ignoreCase = true) ||
               bodyText.contains("Checking your browser", ignoreCase = true) ||
               bodyText.contains("verify you are human", ignoreCase = true) ||
               bodyText.contains("Erişim doğrulanıyor", ignoreCase = true)
    }

    private fun Document.engelDetay(): String {
        return "title='${this.title()}' " +
               "hasMetaBc=${this.selectFirst("meta[name=_bc]") != null} " +
               "snippet='${this.body()?.text()?.take(300)}'"
    }

    // ---------------------------------------------------------------------
    // Çerez okuma
    // ---------------------------------------------------------------------
    private fun tarayiciCerezleri(hedefUrl: String = mainUrl): Map<String, String> = runCatching {
        val cm = CookieManager.getInstance()
        val ham = cm.getCookie(hedefUrl).orEmpty()
        ham.split(";").mapNotNull {
            val parca = it.trim().split("=", limit = 2)
            if (parca.size == 2 && parca[0].isNotBlank()) parca[0] to parca[1] else null
        }.toMap()
    }.getOrDefault(emptyMap())

    // ---------------------------------------------------------------------
    // Doğrulama (force parametreli) — engel sayfasından kaçınmak için
    // doğrulama URL'si olarak gerçek hedef sayfayı kullan
    // ---------------------------------------------------------------------
    private suspend fun dogrula(url: String, force: Boolean = false): Boolean = dogrulamaKilidi.withLock {
        if (!force && System.currentTimeMillis() - sonDogrulama < 45_000L && dogrulamaBasarili) {
            return@withLock true
        }

        // Önce WebView ile hedef sayfayı aç, cf_clearance'nın yazılmasını bekle
        runCatching {
            WebViewResolver(
                interceptUrl = Regex("""(/ajax-player-config|\.m3u8|/cdn-cgi/challenge-platform/)"""),
                userAgent    = USER_AGENT,
                useOkhttp    = false,
                timeout      = 30_000L
            ).resolveUsingWebView(url, referer = "${mainUrl}/")
        }.onFailure { Log.w("DZP", "doğrulama » ${it.message}") }

        val cerezler = tarayiciCerezleri(url) + tarayiciCerezleri(mainUrl)
        if (cerezler.isNotEmpty()) dogrulamaCerezleri = cerezler
        sonDogrulama      = System.currentTimeMillis()
        dogrulamaBasarili = cerezler.keys.any { it.contains("cf_clearance") } || cerezler.isNotEmpty()

        Log.d("DZP", "doğrulama sonucu » başarılı=$dogrulamaBasarili çerez=${cerezler.size}")
        dogrulamaBasarili
    }

    private var uyarildi = false
    private fun dogrulamaUyarisi() {
        if (uyarildi) return
        uyarildi = true
        runCatching {
            CommonActivity.showToast(
                "DiziPal: doğrulama geçilemedi. Telefonda Ayarlar → Özel DNS → dns.google yapıp tekrar deneyin.",
                1
            )
        }
    }

    // ---------------------------------------------------------------------
    // Sayfa getir (otomatik retry'lı)
    // ---------------------------------------------------------------------
    private suspend fun sayfaGetir(url: String, referer: String = "${mainUrl}/"): NiceResponse {
        if (dogrulamaCerezleri.isEmpty()) dogrulamaCerezleri = tarayiciCerezleri(url)
        val basliklar = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8"
        )

        var yanit = app.get(url, referer = referer, headers = basliklar, cookies = dogrulamaCerezleri)

        if (yanit.document.engelSayfasi()) {
            Log.d("DZP", "engel/doğrulama sayfası » $url ${yanit.document.engelDetay()}")
            if (dogrula(url, force = true)) {
                yanit = app.get(url, referer = referer, headers = basliklar, cookies = dogrulamaCerezleri)
                dogrulamaBasarili = !yanit.document.engelSayfasi()
            }
        }
        return yanit
    }

    // ---------------------------------------------------------------------
    // Ana sayfa
    // ---------------------------------------------------------------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sayfali = request.data.endsWith("/bolumler") ||
                      request.data.endsWith("/diziler") ||
                      request.data.endsWith("/filmler") ||
                      request.data.endsWith("/anime")
        if (!sayfali && page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)

        val url      = if (page > 1) "${request.data}?page=${page}" else request.data
        val document = sayfaGetir(url).document

        val home = if (request.data.endsWith("/bolumler")) {
            document.select("a.episode-list-item").mapNotNull { it.sonBolumler() }
        } else {
            document.select("li.content-card a.card-link, .content-card a.card-link").mapNotNull { it.toSearchResult() }
        }

        return newHomePageResponse(request.name, home, hasNext = sayfali && home.isNotEmpty())
    }

    private fun Element.sonBolumler(): SearchResponse? {
        val name      = this.selectFirst("span.ep-title")?.text()?.trim() ?: return null
        val episode   = this.selectFirst("span.ep-info")?.text()?.trim()?.replace(". Sezon ", "x")?.replace(". Bölüm", "")
        val href      = fixUrlNull(this.attr("href")) ?: return null
        val posterUrl = fixUrlNull(this.selectFirst("img")?.let { it.attr("data-src").ifBlank { it.attr("src") } })

        return newTvSeriesSearchResponse(if (episode != null) "$name $episode" else name, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
        }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title     = this.selectFirst("h3.card-title")?.text()?.trim() ?: return null
        val href      = fixUrlNull(this.attr("href")) ?: return null
        val posterUrl = fixUrlNull(this.selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src").takeUnless { s -> s.startsWith("data:") } ?: "" }
        })
        val score     = this.selectFirst("span.card-rating")?.text()?.trim()
        val year      = this.selectFirst("span.card-year")?.text()?.trim()?.toIntOrNull()

        return if (href.contains("/film/")) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.year      = year
                this.score     = Score.from10(score)
            }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.year      = year
                this.score     = Score.from10(score)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val document = sayfaGetir("${mainUrl}/arama?q=${java.net.URLEncoder.encode(query, "UTF-8")}").document
        return document.select("li.content-card a.card-link, .content-card a.card-link").mapNotNull { it.toSearchResult() }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ---------------------------------------------------------------------
    // Load
    // ---------------------------------------------------------------------
    override suspend fun load(url: String): LoadResponse? {
        if (url.contains("/film/")) {
            val document = sayfaGetir(url).document
            if (document.engelSayfasi()) { dogrulamaUyarisi(); return null }
            return loadMovie(url, document)
        }
        if (!url.contains("/bolum/")) return loadSeries(url, sayfaGetir(url).document)

        val tahmin = Regex("""/bolum/(.+?)-\d+-sezon-\d+-bolum""").find(url)?.groupValues?.get(1)?.let { "${mainUrl}/dizi/$it" }
        if (tahmin != null) {
            val yanit = sayfaGetir(tahmin)
            if (yanit.isSuccessful && !yanit.document.engelSayfasi()) {
                loadSeries(tahmin, yanit.document)?.let { return it }
            }
        }

        val bolumSayfasi = sayfaGetir(url).document
        val dizi = fixUrlNull(
            bolumSayfasi.selectFirst("a.ep-nav-all[href*='/dizi/'], a.btn-watch-first[href*='/dizi/'], a[href*='/dizi/']:containsOwn(Tüm Bölümler)")?.attr("href")
        ) ?: return null
        return loadSeries(dizi, sayfaGetir(dizi, referer = url).document)
    }

    private fun Document.bilgi(label: String): Element? {
        return this.select("div.sidebar-info div.info-row").firstOrNull {
            it.selectFirst("span.info-label")?.text()?.trim().equals(label, ignoreCase = true)
        }?.selectFirst("span.info-value")
    }

    private suspend fun loadSeries(url: String, document: Document): LoadResponse? {
        val title       = document.selectFirst("h1.series-title")?.text()?.trim() ?: return null
        val poster      = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
        val background  = document.selectFirst("div.series-hero")?.attr("style")
            ?.substringAfter("url('", "")?.substringBefore("')")?.takeIf { it.isNotBlank() }
        val description = document.selectFirst("p.series-description")?.text()?.trim()
        val year        = document.bilgi("Yıl")?.text()?.trim()?.toIntOrNull()
        val score       = document.bilgi("IMDB")?.text()?.trim()
        val tags        = document.bilgi("Kategoriler")?.select("a")?.map { it.text().trim() }
        val actors      = document.select("div.sidebar-cast div.cast-item").mapNotNull {
            val name = it.selectFirst("span.actor-name")?.text()?.trim() ?: return@mapNotNull null
            Actor(name) to it.selectFirst("span.actor-role")?.text()?.trim()
        }

        val episodes = document.select("a.detail-episode-item").mapNotNull {
            val epHref     = fixUrlNull(it.attr("href")) ?: return@mapNotNull null
            val epTitleRaw = it.selectFirst("div.detail-episode-title")?.text()?.trim() ?: ""
            val epSubtitle = it.selectFirst("div.detail-episode-subtitle")?.text()?.trim()
            val epSeason   = Regex("""(\d+)\.\s*Sezon""").find(epTitleRaw)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""-(\d+)-sezon""").find(epHref)?.groupValues?.get(1)?.toIntOrNull()
            val epEpisode  = Regex("""(\d+)\.\s*Bölüm""").find(epTitleRaw)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""-(\d+)-bolum""").find(epHref)?.groupValues?.get(1)?.toIntOrNull()

            newEpisode(epHref) {
                this.name    = epSubtitle?.takeIf { s -> s.isNotBlank() } ?: "${epEpisode ?: ""}. Bölüm"
                this.season  = epSeason
                this.episode = epEpisode
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl           = poster
            this.backgroundPosterUrl = background
            this.year                = year
            this.plot                = description
            this.tags                = tags
            this.score               = Score.from10(score)
            addActors(actors)
        }
    }

    private suspend fun loadMovie(url: String, document: Document): LoadResponse? {
        val title       = document.selectFirst("h1.film-title, div.watch-title-top h1")?.text()?.trim() ?: return null
        val poster      = fixUrlNull(document.selectFirst("div.film-poster img")?.attr("src"))
            ?: fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
        val meta        = document.select("div.film-meta span").map { it.text().trim() }
        val year        = meta.firstOrNull { it.matches(Regex("""\d{4}""")) }?.toIntOrNull()
        val duration    = meta.firstOrNull { it.endsWith("dk") }?.replace("dk", "")?.trim()?.toIntOrNull()
        val score       = document.selectFirst("div.film-meta span.rating")?.text()?.replace("IMDB", "")?.trim()
        val description = document.selectFirst("div.film-description")?.text()?.trim()
        val tags        = document.select("div.film-categories a.category-tag").map { it.text().trim() }
        val actors      = document.select("div.film-cast span.cast-tag").map { Actor(it.text().trim()) }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.year      = year
            this.duration  = duration
            this.plot      = description
            this.tags      = tags
            this.score     = Score.from10(score)
            addActors(actors)
        }
    }

    // ---------------------------------------------------------------------
    // loadLinks — düzeltilmiş sürüm
    // ---------------------------------------------------------------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.e("DZP", "loadLinks başladı » $data")

        var sayfa = sayfaGetir(data)

        // Engel sayfası işleme
        if (sayfa.document.engelSayfasi()) {
            Log.e("DZP", "engel sayfası (1. deneme) » ${sayfa.document.engelDetay()}")
            sonDogrulama = 0L
            dogrulamaBasarili = false
            dogrula(data, force = true)
            sayfa = sayfaGetir(data)

            if (sayfa.document.engelSayfasi()) {
                Log.e("DZP", "yeniden doğrulama sonrası hâlâ engelli » ${sayfa.document.engelDetay()}")
                // WebView doğrudan yakalama, ancak yakalananın oynatıcı kaynağı olduğundan emin ol
                val resolved = runCatching {
                    WebViewResolver(
                        interceptUrl = Regex("""(\.m3u8|dplayer|nm\.php|embed-[a-z0-9]+\.html)"""),
                        userAgent    = USER_AGENT,
                        useOkhttp    = false,
                        timeout      = 30_000L
                    ).resolveUsingWebView(data, referer = "${mainUrl}/")
                }.getOrNull()

                val yakalanan = resolved?.first?.url?.toString()
                if (!yakalanan.isNullOrBlank() && !yakalanan.contains("ajax-player-config")) {
                    Log.e("DZP", "WebView engel sayfasından yakaladı » $yakalanan")
                    return handleResolved(yakalanan, data, subtitleCallback, callback)
                }

                dogrulamaUyarisi()
                return false
            }
        }

        val document = sayfa.document

        val aktifOrigin = runCatching {
            val uri = URI(sayfa.url)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault(mainUrl)

        val rawHtml   = sayfa.text
        val dataCfg   = document.selectFirst("#videoContainer")?.attr("data-cfg")?.takeIf { it.isNotBlank() }
        val initCfg   = Regex("""player_init\s+cfg=([A-Za-z0-9_\-]+)""").find(rawHtml)?.groupValues?.get(1)
        val cfgList   = listOfNotNull(dataCfg, initCfg).distinct()

        if (cfgList.isEmpty()) {
            Log.e("DZP", "cfg bulunamadı! Title: ${document.title()}")
            // cfg yoksa doğrudan WebView dene
            return webViewFallback(sayfa.url, aktifOrigin, subtitleCallback, callback)
        }

        val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()
        val tumCerezler = tarayiciCerezleri(sayfa.url) + dogrulamaCerezleri + sayfa.cookies

        val postHeaders = mutableMapOf(
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to aktifOrigin,
            "Referer" to sayfa.url,
            "User-Agent" to USER_AGENT,
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8"
        )
        if (csrfToken.isNotBlank()) {
            postHeaders["X-CSRF-TOKEN"] = csrfToken
        }

        var video: String? = null
        var configType: String? = null
        var anySuccess = false

        for (cfg in cfgList) {
            val postYanit = runCatching {
                app.post(
                    "${aktifOrigin}/ajax-player-config",
                    data    = mapOf("cfg" to cfg),
                    referer = sayfa.url,
                    cookies = tumCerezler,
                    headers = postHeaders
                )
            }.getOrNull() ?: continue

            val rawJson = postYanit.text
            Log.e("DZP", "ajax-player-config (${postYanit.code}) » ${rawJson.take(250)}")

            val config = AppUtils.tryParseJson<PlayerConfig>(rawJson)
            if (config?.success == true) {
                anySuccess = true
                val cozulmus = config.enc?.let { coz(it) } ?: config.config?.v ?: config.url ?: config.iframe
                if (!cozulmus.isNullOrBlank()) {
                    video = cozulmus
                    configType = config.config?.t
                    break
                }
            }
        }

        // POST başarısız oldu veya video alınamadı → WebView yedekleme
        if (video.isNullOrBlank()) {
            Log.e("DZP", "POST ile alınamadı (success=$anySuccess), WebView yakalayıcı deneniyor...")
            return webViewFallback(sayfa.url, aktifOrigin, subtitleCallback, callback)
        }

        Log.e("DZP", "Hedef video/iframe » $video")
        return handleResolved(video, sayfa.url, subtitleCallback, callback)
    }

    // ---------------------------------------------------------------------
    // WebView yedekleme (filtreleme eklendi)
    // ---------------------------------------------------------------------
    private suspend fun webViewFallback(
        pageUrl: String,
        aktifOrigin: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val resolved = runCatching {
            WebViewResolver(
                interceptUrl = Regex("""(\.m3u8|dplayer|nm\.php|embed-[a-z0-9]+\.html|master\.m3u8)"""),
                userAgent    = USER_AGENT,
                useOkhttp    = false,
                timeout      = 30_000L
            ).resolveUsingWebView(pageUrl, referer = "${aktifOrigin}/")
        }.getOrNull()

        val yakalananUrl = resolved?.first?.url?.toString()

        // Kritik: ajax-player-config gibi API çağrılarını filtrele, sadece gerçek oynatıcı kaynaklarını kabul et
        if (!yakalananUrl.isNullOrBlank() &&
            !yakalananUrl.contains("ajax-player-config") &&
            !yakalananUrl.endsWith("/ajax-player-config")
        ) {
            Log.e("DZP", "WebView yakaladı » $yakalananUrl")
            return handleResolved(yakalananUrl, pageUrl, subtitleCallback, callback)
        }

        Log.e("DZP", "WebView de kaynak yakalayamadı (yakalanan: $yakalananUrl)")
        return false
    }

    // ---------------------------------------------------------------------
    // Yakalanan/çözülen URL'yi uygun extractor'a yönlendir
    // ---------------------------------------------------------------------
    private suspend fun handleResolved(
        videoRaw: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val aktifOrigin = runCatching {
            val uri = URI(refererUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault(mainUrl)

        val iframe = if (videoRaw.contains("<iframe")) {
            Regex("""src=["']([^"']+)["']""").find(videoRaw)?.groupValues?.get(1) ?: return false
        } else {
            videoRaw
        }

        // 1. NP_CONFIG / dplayer82 oynatıcısı
        if (iframe.contains("dplayer") || iframe.contains("/nm.php")) {
            if (extractNpPlayer(iframe, "${aktifOrigin}/", subtitleCallback, callback)) return true
        }

        // 2. Doğrudan M3U8 akışı
        if (iframe.contains(".m3u8")) {
            val origin = runCatching {
                val uri = URI(iframe)
                "${uri.scheme}://${uri.host}"
            }.getOrDefault(aktifOrigin)
            callback.invoke(
                newExtractorLink(this.name, this.name, iframe, ExtractorLinkType.M3U8) {
                    this.referer = if (origin != aktifOrigin) "$origin/" else "${aktifOrigin}/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf(
                        "Referer" to (if (origin != aktifOrigin) "$origin/" else "${aktifOrigin}/"),
                        "Origin" to origin,
                        "User-Agent" to USER_AGENT
                    )
                }
            )
            return true
        }

        // 3. XFileSharing / JWPlayer embed
        if (Regex("""/embed-[a-z0-9]+\.html""").containsMatchIn(iframe) || iframe.contains("superadjacentsoddenly")) {
            if (extractJwEmbed(iframe, "${aktifOrigin}/", subtitleCallback, callback)) return true
        }

        // 4. formationfeed.net özel embed (logcat'te görülen)
        if (iframe.contains("formationfeed.net")) {
            if (extractJwEmbed(iframe, "${aktifOrigin}/", subtitleCallback, callback)) return true
        }

        // 5. Diğer genel oynatıcılar
        return loadExtractor(iframe, "${aktifOrigin}/", subtitleCallback, callback)
    }

    // ---------------------------------------------------------------------
    // JW / XFileSharing embed
    // ---------------------------------------------------------------------
    private suspend fun extractJwEmbed(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(
                embedUrl,
                referer = refererUrl,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8"
                )
            ).text
        }.getOrNull() ?: return false

        val unpacked = getAndUnpack(html)
        val targetText = if (unpacked.contains("master.m3u8") || unpacked.contains("sources:")) unpacked else html

        val aesToken = Regex("""aes[Tt]oken\s*:\s*["']([^"']+)["']""")
            .find(targetText)?.groupValues?.get(1)

        val withCreds = Regex("""withCredentials\s*:\s*true""").containsMatchIn(targetText)
        val jwCookies = if (withCreds) tarayiciCerezleri(embedUrl) else emptyMap()

        var m3u8Url = Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""")
            .find(targetText)?.groupValues?.get(1) ?: return false

        if (!aesToken.isNullOrBlank() && !m3u8Url.contains("token=")) {
            val sep = if (m3u8Url.contains("?")) "&" else "?"
            m3u8Url = "$m3u8Url${sep}token=$aesToken"
        }

        Regex("""(?:file|src)\s*:\s*["'](https?://[^"']+\.(?:vtt|srt)[^"']*)["'][^}]*?label\s*:\s*["']([^"']+)["']""")
            .findAll(targetText).forEach { match ->
                subtitleCallback.invoke(SubtitleFile(match.groupValues[2], match.groupValues[1]))
            }

        val origin = runCatching {
            val uri = URI(embedUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault(refererUrl.trimEnd('/'))

        val headers = mutableMapOf(
            "Referer" to "$origin/",
            "Origin" to origin,
            "User-Agent" to USER_AGENT
        )
        if (jwCookies.isNotEmpty()) {
            headers["Cookie"] = jwCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        callback.invoke(
            newExtractorLink(
                source  = this.name,
                name    = "${this.name} (HLS)",
                url     = m3u8Url,
                type    = ExtractorLinkType.M3U8
            ) {
                this.referer = "$origin/"
                this.quality = Qualities.Unknown.value
                this.headers = headers
            }
        )
        return true
    }

    // ---------------------------------------------------------------------
    // NP_CONFIG / PoW oynatıcı
    // ---------------------------------------------------------------------
    private suspend fun extractNpPlayer(
        iframeUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(
                iframeUrl,
                referer = refererUrl,
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
        }.getOrNull() ?: return false

        val configJson = Regex("""window\.NP_CONFIG\s*=\s*(\{.*?\});\s*(?:window\.localStorage2|</script>)""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: return false

        val npConfig = AppUtils.tryParseJson<NpConfig>(configJson) ?: return false
        val origin = runCatching {
            val uri = URI(iframeUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault("https://four.dplayer82.site")

        npConfig.subtitles?.forEach { sub ->
            val subUrl = sub.url ?: return@forEach
            val label = sub.label ?: sub.lang ?: "Altyazı"
            subtitleCallback.invoke(SubtitleFile(label, subUrl))
        }

        val gateSalt = Regex("""String\.fromCharCode\(([\d,\s]+)\)""")
            .find(html)?.groupValues?.get(1)
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull()?.toChar() }
            ?.joinToString("") ?: ""

        val gateN = npConfig.gate?.n
        val gateB = npConfig.gate?.b ?: 12
        var powSolution: String? = null

        if (!gateN.isNullOrBlank() && gateSalt.isNotEmpty()) {
            powSolution = solveNpGate(gateN, gateSalt, gateB)
            Log.d("DZP", "NP_GATE çözüldü » n=$gateN, sol=$powSolution")
        }

        var foundAny = false
        npConfig.sources?.forEach { src ->
            var masterUrl = src.master ?: return@forEach
            if (!powSolution.isNullOrBlank() && !masterUrl.contains("pow=")) {
                val sep = if (masterUrl.contains("?")) "&" else "?"
                masterUrl = "$masterUrl${sep}pow=$powSolution&n=$gateN"
            }

            val headers = mutableMapOf(
                "Referer" to "$origin/",
                "Origin" to origin,
                "User-Agent" to USER_AGENT
            )
            if (!powSolution.isNullOrBlank()) {
                headers["X-NP-Gate"] = powSolution
            }

            callback.invoke(
                newExtractorLink(
                    source  = this.name,
                    name    = "${this.name} - ${src.title ?: "Orijinal"}",
                    url     = masterUrl,
                    type    = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$origin/"
                    this.quality = Qualities.Unknown.value
                    this.headers = headers
                }
            )
            foundAny = true
        }

        return foundAny
    }

    private fun solveNpGate(zb: String, salt: String, bits: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val mask = (1 shl bits) - 1
        for (qh in 0 until 10_000_000) {
            val rhw = qh.toString()
            val input = "$zb$salt$rhw$salt".toByteArray(Charsets.UTF_8)
            val hash = digest.digest(input)
            if (hash.size >= 3 && ((hash[2].toInt() and 0xFF) and mask) == 0) {
                return rhw
            }
        }
        return ""
    }

    private fun coz(enc: EncData): String? {
        return runCatching {
            val k1  = base64DecodeArray(enc.k1 ?: return null)
            val k2  = base64DecodeArray(enc.k2 ?: return null)
            val key = ByteArray(minOf(k1.size, k2.size)) { (k1[it].toInt() xor k2[it].toInt()).toByte() }
            val iv  = base64DecodeArray(enc.iv ?: return null)
            val ct  = base64DecodeArray(enc.c ?: return null)

            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    data class PlayerConfig(
        @JsonProperty("success") val success: Boolean?   = null,
        @JsonProperty("config")  val config: ConfigData? = null,
        @JsonProperty("enc")     val enc: EncData?       = null,
        @JsonProperty("url")     val url: String?        = null,
        @JsonProperty("iframe")  val iframe: String?     = null
    )

    data class ConfigData(
        @JsonProperty("v") val v: String? = null,
        @JsonProperty("t") val t: String? = null,
        @JsonProperty("p") val p: String? = null
    )

    data class EncData(
        @JsonProperty("c")  val c: String?  = null,
        @JsonProperty("iv") val iv: String? = null,
        @JsonProperty("k1") val k1: String? = null,
        @JsonProperty("k2") val k2: String? = null
    )

    data class NpConfig(
        @JsonProperty("sources")   val sources: List<NpSource>?     = null,
        @JsonProperty("subtitles") val subtitles: List<NpSubtitle>? = null,
        @JsonProperty("gate")      val gate: NpGate?                = null
    )

    data class NpSource(
        @JsonProperty("title")  val title: String?  = null,
        @JsonProperty("kind")   val kind: String?   = null,
        @JsonProperty("master") val master: String? = null
    )

    data class NpSubtitle(
        @JsonProperty("label")  val label: String?   = null,
        @JsonProperty("lang")   val lang: String?    = null,
        @JsonProperty("forced") val forced: Boolean? = null,
        @JsonProperty("url")    val url: String?     = null
    )

    data class NpGate(
        @JsonProperty("n") val n: String? = null,
        @JsonProperty("b") val b: Int?    = null
    )
}
