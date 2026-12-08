package com.Blockades

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

class HDFilmCehennemi : MainAPI() {
    override var mainUrl = "https://www.hdfilmcehennemi.nl" // Güncel domaini kontrol et
    override var name = "HDFilmCehennemi"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
        val document = app.get(url).document
        val homeItems = document.select("div.movie-box, article.film-item").mapNotNull { it.toSearchResult() }
        return newHomePageResponse(
            list = listOf(HomePageList("Son Eklenenler", homeItems, isHorizontalImages = true)),
            hasNext = document.select("a.next, a[rel=next]").isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        // encodeUrl yerine URLEncoder kullanıyoruz
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/?s=$encodedQuery"
        val document = app.get(url).document
        return document.select("div.movie-box, article.film-item, div.result-item").mapNotNull { it.toSearchResult() }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = this.selectFirst("h2, h3, .title a")?.text()?.trim() ?: return null
        val href = this.selectFirst("a")?.attr("href") ?: return null
        val poster = this.selectFirst("img")?.let {
            it.attr("data-src").ifEmpty { it.attr("src") }
        }?.let { fixUrlNull(it) }

        return newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
            this.posterUrl = poster
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val title = document.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = document.selectFirst("div.poster img, meta[property=og:image]")
            ?.let { it.attr("content").ifEmpty { it.attr("src") } }
            ?.let { fixUrlNull(it) }
        val description = document.selectFirst("div.description, div.ozet, meta[name=description]")
            ?.let { it.attr("content").ifEmpty { it.text() } }?.trim()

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
        document.select("div.sezon, div.season").forEachIndexed { seasonIndex, seasonEl ->
            val seasonNum = seasonIndex + 1
            seasonEl.select("a.bolum, a.episode").forEachIndexed { epIndex, epEl ->
                val epUrl = fixUrlNull(epEl.attr("href")) ?: return@forEachIndexed
                episodes.add(newEpisode(epUrl) {
                    this.season = seasonNum
                    this.episode = epIndex + 1
                    this.name = epEl.text().trim()
                })
            }
        }
        return episodes
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        val iframeUrls = document.select("iframe[src], iframe[data-src]")
            .mapNotNull { it.attr("data-src").ifEmpty { it.attr("src") } }
            .map { fixUrl(it) }
            .filter { it.isNotBlank() }

        var found = false
        for (iframe in iframeUrls) {
            // CloudStream'in yerleşik extractor'larını dene
            if (loadExtractor(iframe, data, subtitleCallback, callback)) {
                found = true
            }
        }
        // Eğer hiçbir extractor çalışmazsa, buraya özel çözümleme eklenebilir
        return found
    }
}
