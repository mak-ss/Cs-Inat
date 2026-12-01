package com.Blockades

import android.util.Log
import android.webkit.CookieManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.delay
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

    private var diagAdim = 0
    private fun diag(adim: String, mesaj: String) {
        Log.e("DZP-DIAG", "[$diagAdim] $adim » $mesaj")
    }

    private var dogrulamaCerezleri: Map<String, String> = emptyMap()
    private var sonDogrulama       = 0L
    private var dogrulamaBasarili  = false
    private val dogrulamaKilidi    = Mutex()

    // _ct çerezinden token okuma (JS _gt() ile uyumlu)
    private fun ctToken(cerezler: Map<String, String> = dogrulamaCerezleri): String {
        return cerezler["_ct"] ?: cerezler["_tkn"] ?: ""
    }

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

    private fun tarayiciCerezleri(hedefUrl: String = mainUrl): Map<String, String> = runCatching {
        val cm = CookieManager.getInstance()
        val ham = cm.getCookie(hedefUrl).orEmpty()
        ham.split(";").mapNotNull {
            val parca = it.trim().split("=", limit = 2)
            if (parca.size == 2 && parca[0].isNotBlank()) parca[0] to parca[1] else null
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun diagCerezler(etiket: String, cerezler: Map<String, String>) {
        val kritik = listOf("cf_clearance", "_bc", "_ct", "_tkn", "PHPSESSID", "XSRF-TOKEN", "laravel_session")
        val bulunan = kritik.filter { cerezler.containsKey(it) }
        diag("ÇEREZ/$etiket", "toplam=${cerezler.size} kritik=${bulunan.ifEmpty { listOf("YOK") }}")
    }

    // ---------------------------------------------------------------------
    // Doğrulama — _ct / _bc çerezlerini bekle
    // ---------------------------------------------------------------------
    private suspend fun dogrula(url: String, force: Boolean = false): Boolean = dogrulamaKilidi.withLock {
        if (!force && System.currentTimeMillis() - sonDogrulama < 45_000L && dogrulamaBasarili) {
            diag("DOĞRULAMA", "önbellekten atlandı (45sn içinde)")
            return@withLock true
        }

        diag("DOĞRULAMA", "başladı url=$url force=$force")
        diagCerezler("öncesi", tarayiciCerezleri(url) + tarayiciCerezleri(mainUrl))

        var basarili = false

        for (deneme in 1..3) {
            diag("DOĞRULAMA", "deneme #$deneme başlıyor")

            runCatching {
                WebViewResolver(
                    interceptUrl = Regex("""(/ajax-player-config|/ajax-token|\.m3u8|/cdn-cgi/challenge-platform/)"""),
                    userAgent    = USER_AGENT,
                    useOkhttp    = false,
                    timeout      = 45_000L
                ).resolveUsingWebView(url, referer = "${mainUrl}/")
            }.onFailure { diag("DOĞRULAMA", "deneme #$deneme WebView HATA » ${it.message}") }
             .onSuccess { diag("DOĞRULAMA", "deneme #$deneme WebView OK » yakalanan=${it.first?.url}") }

            delay(2_500L)

            val cerezler = tarayiciCerezleri(url) + tarayiciCerezleri(mainUrl)
            if (cerezler.isNotEmpty()) dogrulamaCerezleri = cerezler
            diagCerezler("deneme#$deneme", cerezler)

            val cfVar = cerezler.keys.any { it.contains("cf_clearance") }
            val bcVar = cerezler.keys.any { it.contains("_bc") }
            val ctVar = cerezler.keys.any { it.contains("_ct") }
            diag("DOĞRULAMA", "deneme #$deneme cf=$cfVar _bc=$bcVar _ct=$ctVar")

            if (cfVar || bcVar || ctVar) {
                basarili = true
                diag("DOĞRULAMA", "deneme #$deneme BAŞARILI")
                break
            }

            delay(1_500L)
        }

        sonDogrulama      = System.currentTimeMillis()
        dogrulamaBasarili = basarili
        diag("DOĞRULAMA", "sonuç başarılı=$basarili çerez=${dogrulamaCerezleri.size}")
        basarili
    }

    // ---------------------------------------------------------------------
    // Sayfa getir
    // ---------------------------------------------------------------------
    private suspend fun sayfaGetir(url: String, referer: String = "${mainUrl}/"): NiceResponse {
        if (dogrulamaCerezleri.isEmpty()) dogrulamaCerezleri = tarayiciCerezleri(url)
        val basliklar = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8"
        )

        diag("SAYFA", "GET $url (çerez=${dogrulamaCerezleri.size})")
        var yanit = app.get(url, referer = referer, headers = basliklar, cookies = dogrulamaCerezleri)
        diag("SAYFA", "GET $url → kod=${yanit.code} engel=${yanit.document.engelSayfasi()}")

        if (yanit.document.engelSayfasi()) {
            diag("SAYFA", "ENGEL » ${yanit.document.engelDetay()}")
            if (dogrula(url, force = true)) {
                yanit = app.get(url, referer = referer, headers = basliklar, cookies = dogrulamaCerezleri)
                dogrulamaBasarili = !yanit.document.engelSayfasi()
                diag("SAYFA", "yeniden GET → kod=${yanit.code} engel=${yanit.document.engelSayfasi()}")
            }
        }
        return yanit
    }

    // ---------------------------------------------------------------------
    // _pb beacon — JS'in zorunlu POST'u (cfg geçerliliği için kritik)
    // ---------------------------------------------------------------------
    private suspend fun pbBeacon(sayfaUrl: String) {
        val path = runCatching { URI(sayfaUrl).path }.getOrNull() ?: return
        val match = Regex("""^/(bolum|film)/([^/?#]+)""").find(path) ?: return
        val tip = if (match.groupValues[1] == "bolum") "b:" else "f:"
        val slug = match.groupValues[2]
        val s = tip + slug

        diag("PB", "beacon gönderiliyor s=$s")
        runCatching {
            app.post(
                "${mainUrl}/_pb",
                data = mapOf("s" to s),
                referer = sayfaUrl,
                cookies = dogrulamaCerezleri,
                headers = mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "User-Agent" to USER_AGENT,
                    "Origin" to mainUrl
                )
            )
        }.onFailure { diag("PB", "HATA » ${it.message}") }
         .onSuccess { diag("PB", "yanıt kod=${it.code}") }
    }

    // ---------------------------------------------------------------------
    // ajax-token — _ct çerezi yoksa token al
    // ---------------------------------------------------------------------
    private suspend fun ajaxToken(): String {
        val ct = ctToken()
        if (ct.isNotBlank()) {
            diag("TOKEN", "_ct çerezinden alındı » ${ct.take(20)}…")
            return ct
        }
        val yanit = runCatching {
            app.get(
                "${mainUrl}/ajax-token",
                referer = "${mainUrl}/",
                cookies = dogrulamaCerezleri,
                headers = mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "User-Agent" to USER_AGENT
                )
            )
        }.getOrNull()
        val json = AppUtils.tryParseJson<TokenResponse>(yanit?.text ?: "")
        val token = json?.t ?: ""
        diag("TOKEN", "ajax-token » kod=${yanit?.code} token=${token.take(20)}…")
        if (token.isNotBlank()) {
            dogrulamaCerezleri = dogrulamaCerezleri + ("_ct" to token)
        }
        return token
    }

    // ---------------------------------------------------------------------
    // Ana sayfa / arama / load (değişmedi)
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

    override suspend fun load(url: String): LoadResponse? {
        if (url.contains("/film/")) {
            val document = sayfaGetir(url).document
            if (document.engelSayfasi()) return null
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
    // loadLinks — _pb beacon + ajax-token + success:false yenileme
    // ---------------------------------------------------------------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        diagAdim++
        diag("LOADLINKS", "BAŞLADI » $data")

        // ADIM 1
        var sayfa = sayfaGetir(data)
        diag("ADIM1-SAYFA", "kod=${sayfa.code} url=${sayfa.url} engel=${sayfa.document.engelSayfasi()}")

        // ADIM 2
        if (sayfa.document.engelSayfasi()) {
            diag("ADIM2-ENGEL", "engel tespit » ${sayfa.document.engelDetay()}")
            sonDogrulama = 0L
            dogrulamaBasarili = false
            val dogrulandi = dogrula(data, force = true)
            diag("ADIM2-ENGEL", "doğrulama sonucu=$dogrulandi")
            sayfa = sayfaGetir(data)
            diag("ADIM2-ENGEL", "tekrar GET → kod=${sayfa.code} engel=${sayfa.document.engelSayfasi()}")

            if (sayfa.document.engelSayfasi()) {
                diag("ADIM2-ENGEL", "HÂLÂ ENGEL » WebView yakalayıcıya geçiliyor")
                val resolved = runCatching {
                    WebViewResolver(
                        interceptUrl = Regex("""(\.m3u8|dplayer|nm\.php|embed-[a-z0-9]+\.html|master\.m3u8)"""),
                        userAgent    = USER_AGENT,
                        useOkhttp    = false,
                        timeout      = 30_000L
                    ).resolveUsingWebView(data, referer = "${mainUrl}/")
                }
                resolved.onFailure { diag("ADIM2-ENGEL", "WebView HATA » ${it.message}") }
                val yakalanan = resolved.getOrNull()?.first?.url?.toString()
                diag("ADIM2-ENGEL", "WebView yakaladı » $yakalanan")

                if (!yakalanan.isNullOrBlank() &&
                    !yakalanan.contains("ajax-player-config") &&
                    !yakalanan.contains("/i?v=")
                ) {
                    return handleResolved(yakalanan, data, subtitleCallback, callback)
                }
                diag("ADIM2-ENGEL", "WebView geçerli kaynak yakalayamadı → BAŞARISIZ")
                return false
            }
        }

        // ADIM 3: _pb beacon (cfg geçerliliği için)
        pbBeacon(data)

        // ADIM 4: cfg token'ları
        val document = sayfa.document
        val aktifOrigin = runCatching {
            val uri = URI(sayfa.url)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault(mainUrl)

        val rawHtml   = sayfa.text
        val dataCfg   = document.selectFirst("#videoContainer")?.attr("data-cfg")?.takeIf { it.isNotBlank() }
        val initCfg   = Regex("""player_init\s+cfg=([A-Za-z0-9_\-]+)""").find(rawHtml)?.groupValues?.get(1)
        val cfgList   = listOfNotNull(dataCfg, initCfg).distinct()

        diag("ADIM4-CFG", "dataCfg=${dataCfg?.take(30)} initCfg=${initCfg?.take(30)} toplam=${cfgList.size}")

        if (cfgList.isEmpty()) {
            diag("ADIM4-CFG", "HATA: cfg bulunamadı! html boyut=${rawHtml.length}")
            return webViewFallback(sayfa.url, aktifOrigin, subtitleCallback, callback)
        }

        // ADIM 5: token + POST ajax-player-config
        val token = ajaxToken()
        val tumCerezler = tarayiciCerezleri(sayfa.url) + dogrulamaCerezleri + sayfa.cookies
        diagCerezler("POST-öncesi", tumCerezler)
        diag("ADIM5-POST", "token=${token.take(20)}… çerez=${tumCerezler.size} origin=$aktifOrigin")

        val postHeaders = mutableMapOf(
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to aktifOrigin,
            "Referer" to sayfa.url,
            "User-Agent" to USER_AGENT,
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "Content-Type" to "application/x-www-form-urlencoded",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8"
        )

        var video: String? = null
        var anySuccess = false

        for ((i, cfg) in cfgList.withIndex()) {
            diag("ADIM5-POST", "cfg[$i] gönderiliyor » ${cfg.take(30)}…")
            val postYanit = runCatching {
                app.post(
                    "${aktifOrigin}/ajax-player-config",
                    data    = mapOf("cfg" to cfg),
                    referer = sayfa.url,
                    cookies = tumCerezler,
                    headers = postHeaders
                )
            }
            postYanit.onFailure { diag("ADIM5-POST", "cfg[$i] HATA » ${it.message}") }
            val yanit = postYanit.getOrNull() ?: continue

            val rawJson = yanit.text
            diag("ADIM5-POST", "cfg[$i] kod=${yanit.code} yanıt='${rawJson.take(300)}'")

            val config = AppUtils.tryParseJson<PlayerConfig>(rawJson)
            diag("ADIM5-POST", "cfg[$i] parse=${config != null} success=${config?.success} v=${config?.config?.v?.take(40)} enc=${config?.enc != null}")

            if (config?.success == true) {
                anySuccess = true
                val cozulmus = config.enc?.let {
                    val c = coz(it)
                    diag("ADIM5-POST", "cfg[$i] AES çözme ${if (c != null) "BAŞARILI" else "BAŞARISIZ"}")
                    c
                } ?: config.config?.v ?: config.url ?: config.iframe
                if (!cozulmus.isNullOrBlank()) {
                    video = cozulmus
                    diag("ADIM5-POST", "cfg[$i] video BULUNDU » $video")
                    break
                }
            } else {
                diag("ADIM5-POST", "cfg[$i] success=false (sunucu reddetti)")
            }
        }

        // ADIM 6: success:false ise sayfayı yeniden çek, yeni cfg dene
        if (video.isNullOrBlank() && !anySuccess) {
            diag("ADIM6-RETRY", "success=false → sayfa yeniden çekiliyor (yeni cfg)")
            delay(1_500L)
            val yeniSayfa = sayfaGetir(data, referer = "${aktifOrigin}/")
            val yeniDoc = yeniSayfa.document
            val yeniCfg = yeniDoc.selectFirst("#videoContainer")?.attr("data-cfg")?.takeIf { it.isNotBlank() }
            if (!yeniCfg.isNullOrBlank() && yeniCfg != dataCfg) {
                diag("ADIM6-RETRY", "yeni cfg » ${yeniCfg.take(30)}…")
                pbBeacon(data)
                val retryYanit = runCatching {
                    app.post(
                        "${aktifOrigin}/ajax-player-config",
                        data    = mapOf("cfg" to yeniCfg),
                        referer = yeniSayfa.url,
                        cookies = tumCerezler,
                        headers = postHeaders
                    )
                }.getOrNull()
                val retryJson = retryYanit?.text ?: ""
                diag("ADIM6-RETRY", "yanıt='${retryJson.take(300)}'")
                val retryConfig = AppUtils.tryParseJson<PlayerConfig>(retryJson)
                if (retryConfig?.success == true) {
                    val cozulmus = retryConfig.enc?.let { coz(it) }
                        ?: retryConfig.config?.v ?: retryConfig.url ?: retryConfig.iframe
                    if (!cozulmus.isNullOrBlank()) {
                        video = cozulmus
                        diag("ADIM6-RETRY", "video BULUNDU » $video")
                    }
                }
            } else {
                diag("ADIM6-RETRY", "yeni cfg de yok veya aynı")
            }
        }

        // ADIM 7: WebView yedekleme
        if (video.isNullOrBlank()) {
            diag("ADIM7-WEBVIEW", "POST başarısız → WebView yedekleme")
            return webViewFallback(sayfa.url, aktifOrigin, subtitleCallback, callback)
        }

        // ADIM 8: extractor
        diag("ADIM8-HANDLE", "video=$video")
        return handleResolved(video, sayfa.url, subtitleCallback, callback)
    }

    // ---------------------------------------------------------------------
    // WebView yedekleme
    // ---------------------------------------------------------------------
    private suspend fun webViewFallback(
        pageUrl: String,
        aktifOrigin: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        diag("ADIM7-WEBVIEW", "başladı pageUrl=$pageUrl origin=$aktifOrigin")

        val resolved = runCatching {
            WebViewResolver(
                interceptUrl = Regex("""(\.m3u8|dplayer|nm\.php|embed-[a-z0-9]+\.html|master\.m3u8|/i\?v=)"""),
                userAgent    = USER_AGENT,
                useOkhttp    = false,
                timeout      = 30_000L
            ).resolveUsingWebView(pageUrl, referer = "${aktifOrigin}/")
        }
        resolved.onFailure { diag("ADIM7-WEBVIEW", "HATA » ${it.message}") }

        val yakalananUrl = resolved.getOrNull()?.first?.url?.toString()
        diag("ADIM7-WEBVIEW", "ana yakalanan » $yakalananUrl")

        val gecerli = yakalananUrl?.takeIf { url ->
            !url.contains("ajax-player-config") &&
            (url.contains(".m3u8") || url.contains("dplayer") ||
             url.contains("nm.php") || url.contains("embed-") ||
             url.contains("/i?v="))
        }

        if (!gecerli.isNullOrBlank()) {
            diag("ADIM7-WEBVIEW", "GEÇERLİ kaynak » $gecerli")
            return handleResolved(gecerli, pageUrl, subtitleCallback, callback)
        }

        diag("ADIM7-WEBVIEW", "HATA: geçerli kaynak yok! yakalanan=$yakalananUrl")
        return false
    }

    // ---------------------------------------------------------------------
    // handleResolved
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
        } else videoRaw

        diag("ADIM8-HANDLE", "iframe=$iframe origin=$aktifOrigin")

        if (iframe.contains("dplayer") || iframe.contains("/nm.php")) {
            diag("ADIM8-HANDLE", "→ NP_PLAYER")
            if (extractNpPlayer(iframe, "${aktifOrigin}/", subtitleCallback, callback)) return true
        }

        if (iframe.contains(".m3u8")) {
            diag("ADIM8-HANDLE", "→ M3U8 doğrudan")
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

        if (Regex("""/embed-[a-z0-9]+\.html""").containsMatchIn(iframe) ||
            iframe.contains("superadjacentsoddenly") ||
            iframe.contains("formationfeed.net")) {
            diag("ADIM8-HANDLE", "→ JW_EMBED")
            if (extractJwEmbed(iframe, "${aktifOrigin}/", subtitleCallback, callback)) return true
        }

        diag("ADIM8-HANDLE", "→ loadExtractor genel")
        return loadExtractor(iframe, "${aktifOrigin}/", subtitleCallback, callback)
    }

    // ---------------------------------------------------------------------
    // JW / XFileSharing
    // ---------------------------------------------------------------------
    private suspend fun extractJwEmbed(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        diag("JW", "başladı embedUrl=$embedUrl")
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
        }.getOrNull() ?: run { diag("JW", "HTML alınamadı"); return false }

        diag("JW", "html boyut=${html.length}")
        val unpacked = getAndUnpack(html)
        val targetText = if (unpacked.contains("master.m3u8") || unpacked.contains("sources:")) unpacked else html
        diag("JW", "unpacked=${unpacked != html} boyut=${targetText.length}")

        val aesToken = Regex("""aes[Tt]oken\s*:\s*["']([^"']+)["']""")
            .find(targetText)?.groupValues?.get(1)
        diag("JW", "aesToken=${aesToken?.take(30)}")

        var m3u8Url = Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""")
            .find(targetText)?.groupValues?.get(1)
        diag("JW", "m3u8 ham=$m3u8Url")

        if (m3u8Url == null) {
            m3u8Url = Regex("""(?:source|file|src)\s*:\s*["'](https?://[^"']+)["']""")
                .find(targetText)?.groupValues?.get(1)
        }
        if (m3u8Url == null) { diag("JW", "HATA: m3u8 bulunamadı"); return false }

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

        callback.invoke(
            newExtractorLink(this.name, "${this.name} (HLS)", m3u8Url, ExtractorLinkType.M3U8) {
                this.referer = "$origin/"
                this.quality = Qualities.Unknown.value
                this.headers = mapOf(
                    "Referer" to "$origin/",
                    "Origin" to origin,
                    "User-Agent" to USER_AGENT
                )
            }
        )
        diag("JW", "BAŞARILI m3u8=$m3u8Url")
        return true
    }

    // ---------------------------------------------------------------------
    // NP_CONFIG / PoW
    // ---------------------------------------------------------------------
    private suspend fun extractNpPlayer(
        iframeUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        diag("NP", "başladı iframeUrl=$iframeUrl")
        val html = runCatching {
            app.get(iframeUrl, referer = refererUrl, headers = mapOf("User-Agent" to USER_AGENT)).text
        }.getOrNull() ?: run { diag("NP", "HTML alınamadı"); return false }

        diag("NP", "html boyut=${html.length}")
        val configJson = Regex("""window\.NP_CONFIG\s*=\s*(\{.*?\});\s*(?:window\.localStorage2|</script>)""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
        if (configJson == null) { diag("NP", "HATA: NP_CONFIG bulunamadı"); return false }
        diag("NP", "NP_CONFIG boyut=${configJson.length}")

        val npConfig = AppUtils.tryParseJson<NpConfig>(configJson)
        if (npConfig == null) { diag("NP", "HATA: parse edilemedi"); return false }

        diag("NP", "sources=${npConfig.sources?.size} gate=${npConfig.gate != null}")

        val origin = runCatching {
            val uri = URI(iframeUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault("https://four.dplayer82.site")

        npConfig.subtitles?.forEach { sub ->
            val subUrl = sub.url ?: return@forEach
            subtitleCallback.invoke(SubtitleFile(sub.label ?: sub.lang ?: "Altyazı", subUrl))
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
            diag("NP", "PoW n=$gateN sol=$powSolution")
        }

        var foundAny = false
        npConfig.sources?.forEach { src ->
            var masterUrl = src.master ?: return@forEach
            if (!powSolution.isNullOrBlank() && !masterUrl.contains("pow=")) {
                val sep = if (masterUrl.contains("?")) "&" else "?"
                masterUrl = "$masterUrl${sep}pow=$powSolution&n=$gateN"
            }
            diag("NP", "source '${src.title}' → $masterUrl")
            callback.invoke(
                newExtractorLink(
                    source  = this.name,
                    name    = "${this.name} - ${src.title ?: "Orijinal"}",
                    url     = masterUrl,
                    type    = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$origin/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mutableMapOf(
                        "Referer" to "$origin/",
                        "Origin" to origin,
                        "User-Agent" to USER_AGENT
                    ).apply { if (!powSolution.isNullOrBlank()) put("X-NP-Gate", powSolution) }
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
            val hash = digest.digest("$zb$salt$qh$salt".toByteArray(Charsets.UTF_8))
            if (hash.size >= 3 && ((hash[2].toInt() and 0xFF) and mask) == 0) return qh.toString()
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

    data class TokenResponse(@JsonProperty("t") val t: String? = null)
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
