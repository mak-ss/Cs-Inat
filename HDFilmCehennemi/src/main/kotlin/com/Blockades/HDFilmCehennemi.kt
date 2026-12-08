// ! https://github.com/hexated/cloudstream-extensions-hexated/blob/master/Hdfilmcehennemi/src/main/kotlin/com/hexated/Hdfilmcehennemi.kt

package com.Blockades

package com.example.hdfilmcehennemi

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.extractors.*
import org.jsoup.nodes.Element
import org.jsoup.Jsoup

class HdFilmCehennemi : MainAPI() {
    override var mainUrl = "https://www.hdfilmcehennemi.nl" // Güncel domain değişebilir
    override var name = "HdFilmCehennemi"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    // 1. Ana Sayfa / Kategoriler
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
        val document = app.get(url).document

        val homeItems = document.select("div.movie-box, article.film-item").mapNotNull { it.toSearchResult() }
        
        return newHomePageResponse(
            list = listOf(
                HomePageList(
                    name = "Son Eklenenler",
                    list = homeItems,
                    isHorizontalImages = true
                )
            ),
            hasNext = document.select("a.next, a[rel=next]").isNotEmpty()
        )
    }

    // 2. Arama
    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${query.encodeUrl()}"
        val document = app.get(url).document
        return document.select("div.movie-box, article.film-item, div.result-item").mapNotNull { it.toSearchResult() }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = this.selectFirst("h2, h3, .title a")?.text()?.trim() ?: return null
        val href = this.selectFirst("a")?.attr("href") ?: return null
        val poster = this.selectFirst("img")?.let { 
            it.attr("data-src").ifEmpty { it.attr("src") } 
        }?.let { fixUrlNull(it) }

        return newMovieSearchResponse(
            name = title,
            url = fixUrl(href),
            type = TvType.Movie
        ) {
            this.posterUrl = poster
        }
    }

    // 3. Detay Sayfası (Film veya Dizi)
    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val title = document.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = document.selectFirst("div.poster img, meta[property=og:image]")
            ?.let { it.attr("content").ifEmpty { it.attr("src") } }
            ?.let { fixUrlNull(it) }
        val description = document.selectFirst("div.description, div.ozet, meta[name=description]")
            ?.let { it.attr("content").ifEmpty { it.text() } }?.trim()

        // Dizi mi Film mi? (Sezon/Bölüm kontrolü)
        val episodes = document.select("div.episodes a, ul.episode-list a")
        val isSeries = episodes.isNotEmpty() || document.select("div.sezon, div.season").isNotEmpty()

        return if (isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, parseEpisodes(document)) {
                this.posterUrl = poster
                this.plot = description
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
            }
        }
    }

    private fun parseEpisodes(document: org.jsoup.nodes.Document): List<Episode> {
        val episodes = mutableListOf<Episode>()
        // Bu kısım sitenin sezon/bölüm yapısına göre uyarlanmalıdır
        document.select("div.sezon, div.season").forEachIndexed { seasonIndex, seasonEl ->
            val seasonNum = seasonIndex + 1
            seasonEl.select("a.bolum, a.episode").forEachIndexed { epIndex, epEl ->
                val epUrl = fixUrlNull(epEl.attr("href")) ?: return@forEachIndexed
                episodes.add(
                    newEpisode(epUrl) {
                        this.season = seasonNum
                        this.episode = epIndex + 1
                        this.name = epEl.text().trim()
                    }
                )
            }
        }
        return episodes
    }

    // 4. Video Linklerini Çözme (En kritik kısım)
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        
        // Sitedeki alternatif player/iframe'leri bul
        val iframeUrls = document.select("iframe[src], iframe[data-src]")
            .mapNotNull { it.attr("data-src").ifEmpty { it.attr("src") } }
            .map { fixUrl(it) }
            .filter { it.isNotBlank() }

        // Alternatif olarak, sayfa içi JavaScript değişkenlerinden m3u8 arayın
        val pageHtml = document.html()
        val m3u8Regex = Regex("""(https?://[^"'\s]+\.m3u8[^"'\s]*)""")
        val directM3u8 = m3u8Regex.findAll(pageHtml).map { it.groupValues[1] }.toList()

        // Bulunan her iframe'i CloudStream'in extractor kütüphanesi ile çözmeye çalış
        var found = false
        for (iframe in iframeUrls) {
            // loadExtractor, CloudStream'in kayıtlı extractor'larını otomatik dener
            if (loadExtractor(iframe, data, subtitleCallback, callback)) {
                found = true
            }
        }

        // Doğrudan m3u8 bulunduysa ekle
        for (m3u8 in directM3u8) {
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "HdFilmCehennemi Direct",
                    url = m3u8,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = mainUrl
                    this.quality = getQualityFromName(m3u8)
                }
            )
            found = true
        }

        // Eğer hiçbir şey bulunamazsa, sayfadaki gizli input veya script'leri kontrol et
        if (!found) {
            // Buraya sitenin özel şifreleme çözücüsü eklenebilir (JS decoder'ın Kotlin portu)
            // Şu an için bilinmeyen yapı olarak işaretle
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "Bilinmeyen Kaynak (Şifreleme Değişmiş Olabilir)",
                    url = data,
                    type = ExtractorLinkType.VIDEO
                )
            )
        }

        return found
    }
}
