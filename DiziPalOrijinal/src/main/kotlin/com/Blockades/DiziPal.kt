package com.Blockades

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * dizipal1600.com — Next.js App Router (Turbopack) rewrite.
 *
 * The site renders server components, so every page ships its data as an escaped RSC
 * flight payload (`self.__next_f.push([1,"..."])`). Cards are plain anchors:
 *   series -> a.tc[href=/series/<slug>]      movies -> a.tc[href=/movies/<slug>]
 *   episodes -> a.ecl[href=/bolum/<slug>-<s>x<e>]  (empty overlay link, img in parent div.ec)
 * Search lives at /arama-yap?s=<query> (the /arama?q= route is client-side only and 404s).
 *
 * Playback: the player config holds an AES-256-CBC blob (`enc`) plus the password (`k`):
 *   key = PBKDF2-HMAC-SHA512(k, salt, iterations = 999, dkLen = 32)
 * decrypted value is a player URL such as `//sn.dplayer82.site/iframe.php?v=<id>`, which is
 * rewritten to sn.hotlinger.com (same ContentX player, reachable) and handed to the bundled
 * DpSnHotlinger extractor.
 */
class DiziPal : MainAPI() {
    /**
     * Fixed domain — only dizipal1600.com is used. No rotation probing.
     */
    private val domainCandidates = listOf(
        "https://dizipal1600.com"
    )

    override var mainUrl = domainCandidates.first()
    override var name = "DiziPalOrijinal"
    override val hasMainPage = true
    override var lang = "tr"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = listOf(
        MainPageData("Anasayfa", "$mainUrl/"),
        MainPageData("Yeni Bölümler", "$mainUrl/yeni-eklenen-dizi-bolumler"),
        MainPageData("Yabancı Diziler", "$mainUrl/yabanci-dizi-izle"),
        MainPageData("Filmler", "$mainUrl/film-izle"),
        MainPageData("Platform Bölümleri", "$mainUrl/platform-bolumler"),
        MainPageData("Keşfet", "$mainUrl/kesfet"),
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureDomain()
        if (page > 1) return newHomePageResponse(request.name, emptyList())
        val doc = app.get(request.data.replace(domainCandidates.first(), mainUrl)).document
        val items = LinkedHashMap<String, SearchResponse>()

        // Series / movie cards: <a class="tc" href="/series/..."> with img + plain spans
        doc.select("a.tc[href]").forEach { card ->
            val item = cardFromAnchor(card) ?: return@forEach
            items.putIfAbsent(item.url, item)
        }
        // Episode cards: <a class="ecl|sr|mwr" href="/bolum/...">
        doc.select("a.sr[href^=/bolum/], a.ecl[href^=/bolum/], a.mwr[href^=/bolum/]").forEach { card ->
            val item = episodeCardFromAnchor(card) ?: return@forEach
            items.putIfAbsent(item.url, item)
        }
        return newHomePageResponse(request.name, items.values.toList())
    }

    @Volatile private var domainProbed = false

    /**
     * With a single fixed domain there is nothing to probe; mainUrl is already correct.
     */
    private suspend fun ensureDomain() {
        if (domainProbed) return
        domainProbed = true
    }

    override suspend fun search(query: String): List<SearchResponse> {
        ensureDomain()
        val doc = app.get("$mainUrl/arama-yap", params = mapOf("s" to query)).document
        val out = LinkedHashMap<String, SearchResponse>()
        doc.select("a.tc[href], a[href^=/series/], a[href^=/movies/]").forEach { card ->
            val item = cardFromAnchor(card) ?: return@forEach
            out.putIfAbsent(item.url, item)
        }
        return out.values.toList()
    }

    private fun cardFromAnchor(a: org.jsoup.nodes.Element): SearchResponse? {
        val href = a.attr("href").trim()
        val isMovie = href.startsWith("/movies/")
        if (!isMovie && !href.startsWith("/series/")) return null
        val fullUrl = "$mainUrl$href"
        val aria = a.attr("aria-label")

        // Real card structure (home page):
        //   <a class="tc" href="/series/...">
        //     <span class="fr">...<img src="..."></span>
        //     <span><span>Title</span><span>2026 · Dram</span></span>
        //   </a>
        // span.tt is NOT present; title is the first meaningful plain span.
        val spans = a.select("span").map { it.text().trim() }.filter { it.isNotBlank() }
        val label = a.selectFirst("span.tt")?.text()?.trim()
            ?: spans.firstOrNull {
                it.length in 2..120 &&
                    !it.matches(Regex("^\\d{4} · .*")) &&
                    it != "YENİ DİZİ"
            }
        val title = label?.takeIf { it.isNotBlank() }
            ?: aria.substringBefore(",").trim().takeIf { it.isNotBlank() }
            ?: a.text().trim().takeIf { it.isNotBlank() }
            ?: return null

        val poster = posterFromCard(a)
        val year = Regex("\\b(19|20)\\d{2}\\b").find(aria)?.value?.toIntOrNull()
            ?: Regex("\\b(19|20)\\d{2}\\b").find(a.text())?.value?.toIntOrNull()

        return if (isMovie) {
            newMovieSearchResponse(title, fullUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, fullUrl, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    /**
     * Episode cards. Two shapes are present in the HTML:
     *   <div class="ec">
     *     <a class="ecl" href="/bolum/<slug>-<s>x<e>"></a>   <-- empty overlay link
     *     <img src="..."><span class="tn">Title</span><span>2. Sezon 10. Bölüm · 5 saat önce</span>
     *   </div>
     * and the trending list:
     *   <a class="sr" href="/bolum/<slug>-<s>x<e>-c<NN>">
     *     <span>1</span><img src="..."><span class="tn">Title</span>
     *   </a>
     * The regex accepts an optional -c<NN> suffix.
     */
    private fun episodeCardFromAnchor(a: org.jsoup.nodes.Element): SearchResponse? {
        val href = a.attr("href").trim()
        val m = Regex("^/bolum/(.+?)-(\\d+)x(\\d+)(?:-c\\d+)?$").find(href) ?: return null
        val slug = m.groupValues[1]
        val aria = a.attr("aria-label").trim()

        // aria-label: "Title, 2. Sezon 10. Bölüm, 5 saat önce, altyazı"
        val parcalar = aria.split(",").map { it.trim() }.filter { it.isNotBlank() }
        val seriesName = parcalar.firstOrNull {
            !it.startsWith("Son:") &&
                !it.contains("Sezon") &&
                !it.contains("saat") &&
                !it.contains("dakika")
        } ?: a.selectFirst("span.tn")?.text()?.trim()
            ?: (a.parent()?.selectFirst("span.tn")?.text()?.trim())
            ?: slug.replace('-', ' ')

        val bolumEtiketi = Regex("\\d+\\.\\s*Sezon\\s*\\d+\\.\\s*Bölüm").find(aria)?.value
            ?: a.select("span").map { it.text().trim() }
                .firstOrNull { it.contains("Sezon") && it.contains("Bölüm") }
            ?: (a.parent()?.select("span")?.map { it.text().trim() }
                ?.firstOrNull { it.contains("Sezon") && it.contains("Bölüm") })
            ?: "${m.groupValues[2]}. Sezon ${m.groupValues[3]}. Bölüm"

        val title = "$seriesName - $bolumEtiketi"
        val poster = posterFromCard(a)
        return newTvSeriesSearchResponse(title, "$mainUrl/series/$slug", TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        ensureDomain()
        val html = unescape(app.get(url).text)
        val isMovie = url.contains("/movies/") || url.contains("/film/")

        val title = firstGroup(html, "\"mjTitle\":\"([^\"]+)\"")
            ?: app.get(url).document.selectFirst("h1")?.text()?.trim()
            ?: return null
        val poster = firstGroup(html, "\"mjPoster\":\"([^\"]+)\"")
            ?: firstGroup(html, "\"poster\":\"([^\"]+)\"")
            ?: firstGroup(html, "\"cover\":\"([^\"]+)\"")
            ?: firstGroup(html, "\"image\":\"([^\"]+)\"")
            ?: app.get(url).document.selectFirst("img[src]")?.attr("src")?.takeIf { it.isNotBlank() }
        val year = firstGroup(html, "\"mjYear\":\"((?:19|20)\\d{2})")?.toIntOrNull()
        val plot = firstGroup(html, "\"mjOverview\":\"(.*?)\",\"")
        val imdb = firstGroup(html, "\"mjImdb\":\"([0-9.]+)")
        val trailerId = firstGroup(html, "\"trailerRaw\":\"([^\"]+)\"")
        val tags = groupBlock(html, "\"mjGenres\":\\[(.*?)\\]")
            .mapNotNull { Regex("\"label\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
        val cast = groupBlock(html, "\"mjCast\":\\[(.*?)\\]")
            .mapNotNull { Regex("\"label\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) }

        if (isMovie) {
            val response = newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(imdb)
            }
            if (cast.isNotEmpty()) response.addActors(cast)
            if (!trailerId.isNullOrBlank()) {
                runCatching { response.addTrailer("https://www.youtube.com/watch?v=$trailerId") }
            }
            return response
        }

        val episodes = ArrayList<Episode>()
        // 1) Classic RSC season blocks
        Regex(
            "\"no\":(\\d+),\"label\":\"[^\"]*\",\"href\":\"[^\"]*\",\"episodes\":\\[([^\\]]*)\\]"
        ).findAll(html).forEach { season ->
            val seasonNo = season.groupValues[1].toIntOrNull() ?: return@forEach
            Regex("\"n\":(\\d+),\"title\":\"([^\"]*)\",\"date\":\"[^\"]*\",\"href\":\"([^\"]*)\"")
                .findAll(season.groupValues[2]).forEach { ep ->
                    val epNo = ep.groupValues[1].toIntOrNull() ?: return@forEach
                    val epName = ep.groupValues[2].ifBlank { null }
                    val epHref = ep.groupValues[3].ifBlank { return@forEach }
                    episodes.add(newEpisode("$mainUrl$epHref") {
                        this.name = epName
                        this.season = seasonNo
                        this.episode = epNo
                        this.posterUrl = poster
                    })
                }
        }

        // 2) Fallback for the new theme: /sezon-<N>/bolum-<M> or /bolum/<slug>-<N>-bolum
        if (episodes.isEmpty()) {
            val govde = html.replace("\\\"", "\"")
            val hrefs = Regex("""href=["'](/[^"']*(?:-sezon-|sezon-\d+/bolum-|/bolum/)[^"']*)["']""")
                .findAll(govde).map { it.groupValues[1] }.toList()
            for (h in hrefs.distinct()) {
                val s = Regex("""(?:-sezon-|sezon-)(\d+)""").find(h)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val e = Regex("""(?:-bolum-|bolum-)(\d+)""").find(h)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                episodes.add(newEpisode("$mainUrl$h") {
                    this.name = "$e. Bölüm"
                    this.season = s
                    this.episode = e
                    this.posterUrl = poster
                })
            }
        }

        val response = newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.score = Score.from10(imdb)
        }
        if (cast.isNotEmpty()) response.addActors(cast)
        if (!trailerId.isNullOrBlank()) {
            runCatching { response.addTrailer("https://www.youtube.com/watch?v=$trailerId") }
        }
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCine: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureDomain()
        val firstRaw = unescape(app.get(data).text)
        val sources = parseSources(firstRaw)
        val pages = LinkedHashMap<String, String>()
        pages[data] = firstRaw
        sources.forEach { source ->
            val full = if (source.href.startsWith("http")) source.href else "$mainUrl${source.href}"
            if (!pages.containsKey(full)) {
                pages[full] = runCatching { unescape(app.get(full).text) }.getOrNull() ?: return@forEach
            }
        }

        var found = false
        val seen = HashSet<String>()
        pages.forEach { (pageUrl, raw) ->
            val label = sources.firstOrNull {
                val full = if (it.href.startsWith("http")) it.href else "$mainUrl${it.href}"
                full == pageUrl
            }?.label ?: "DiziPal"
            val playerUrl = run {
                val decrypted = decryptPlayer(raw) ?: DpRmk.decryptFromPage(raw) ?: return@forEach
                normalizePlayer(decrypted)
            }
            if (!seen.add(playerUrl)) return@forEach

            val special = when {
                playerUrl.contains("formationfeed") -> DpJwKaynak()
                playerUrl.contains("streamcorecdn") -> DpStreamCore()
                playerUrl.contains("player.html?video=") -> DpVideoPlays()
                else -> null
            }
            if (special != null) {
                runCatching {
                    special.getUrl(playerUrl, "$mainUrl/", subtitleCallback) { link ->
                        callback(renameLink(link, label))
                    }
                }.onSuccess { found = true }
                return@forEach
            }

            val iframe = runCatching { app.get(playerUrl, referer = "$mainUrl/").text }.getOrNull()
                ?: return@forEach

            if (iframe.contains("NP_CONFIG")) {
                runCatching {
                    DpNpPlayer().getUrl(playerUrl, "$mainUrl/", subtitleCallback) { link ->
                        callback(renameLink(link, label))
                    }
                }.onSuccess { found = true }
                return@forEach
            }

            val token = Regex("openPlayer\\('([^']+)'").find(iframe)?.groupValues?.get(1)

            if (token == null) {
                var emitted = false
                runCatching {
                    DpContentX().getUrl(playerUrl, "$mainUrl/", subtitleCallback) { link ->
                        emitted = true
                        callback(renameLink(link, label))
                    }
                }
                if (emitted) {
                    found = true
                    return@forEach
                }
                runCatching { loadExtractor(playerUrl, "$mainUrl/", subtitleCallback, callback) }
                    .onSuccess { if (it) found = true }
                return@forEach
            }

            val host = playerUrl.substringAfter("://").substringBefore("/")
            val source2 = "https://$host/source2.php?v=$token"

            runCatching {
                var emitted = false
                DpContentX().getUrl(source2, "$mainUrl/", subtitleCallback) { link ->
                    emitted = true
                    callback(renameLink(link, label))
                }
                if (emitted) found = true
            }
        }
        return found
    }

    private fun renameLink(link: ExtractorLink, newName: String): ExtractorLink = ExtractorLink(
        source = newName,
        name = newName,
        url = link.url,
        referer = link.referer,
        quality = link.quality,
        headers = link.headers,
        extractorData = link.extractorData,
        type = link.type
    )

    // ── poster extraction ────────────────────────────────────────────────

    /**
     * Extract a poster URL from a card element.
     *
     * Important for the current DiziPal theme:
     *  - Series/movie cards wrap the img directly inside <a class="tc">.
     *  - Episode cards use an empty overlay link <a class="ecl">; the img lives in the
     *    parent <div class="ec">, so we fall back to card.parent() when no img is present.
     *  - <img> may carry the URL on src, data-src, data-original, data-lazy-src, data-image
     *    or srcset/data-srcset; background-image: url(...) is also checked.
     */
    private fun posterFromCard(card: org.jsoup.nodes.Element): String? {
        val scope = if (card.selectFirst("img") != null) card else (card.parent() ?: card)

        val img = scope.selectFirst("img")
        if (img != null) {
            val srcset = img.attr("srcset").ifBlank { img.attr("data-srcset") }
            if (srcset.isNotBlank()) {
                srcset.split(",")
                    .map { it.trim().substringBefore(" ").trim() }
                    .lastOrNull { it.isNotBlank() && !it.startsWith("data:") }
                    ?.let { return absolutePoster(it) }
            }
            for (attr in listOf("src", "data-src", "data-original", "data-lazy-src", "data-image")) {
                val v = img.attr(attr).trim()
                if (v.isNotBlank() && !v.startsWith("data:")) return absolutePoster(v)
            }
        }

        scope.selectFirst("source[srcset], source[data-srcset]")?.let { src ->
            val v = src.attr("srcset").ifBlank { src.attr("data-srcset") }.trim()
            if (v.isNotBlank()) return absolutePoster(v.substringBefore(" ").trim())
        }

        val bg = scope.attr("style") + " " +
            (scope.selectFirst("[style*=background-image]")?.attr("style") ?: "")
        Regex("""url\(['"]?([^'")]+)['"]?\)""").find(bg)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?.let { return absolutePoster(it) }

        return null
    }

    /** Make relative / protocol-relative URLs absolute against mainUrl. */
    private fun absolutePoster(u: String): String {
        val s = u.trim()
        return when {
            s.startsWith("http://") || s.startsWith("https://") -> s
            s.startsWith("//") -> "https:$s"
            s.startsWith("/") -> "$mainUrl$s"
            else -> "$mainUrl/$s"
        }
    }

    // ── player payload ────────────────────────────────────────────────────

    private data class DpSource(val label: String, val href: String)

    private fun parseSources(raw: String): List<DpSource> {
        val playerPos = raw.indexOf("\"player\":{").takeIf { it >= 0 } ?: return emptyList()
        val arrPos = raw.indexOf("\"sources\":", playerPos)
        if (arrPos < 0) return emptyList()
        val arr = jsonBlock(raw, arrPos + "\"sources\":".length) ?: return emptyList()
        return Regex("\\{[^{}]*\\}").findAll(arr).mapNotNull { m ->
            val href = Regex("\"href\":\"([^\"]+)\"").find(m.value)?.groupValues?.get(1) ?: return@mapNotNull null
            val label = Regex("\"label\":\"([^\"]+)\"").find(m.value)?.groupValues?.get(1) ?: return@mapNotNull null
            DpSource(label, href)
        }.toList()
    }

    private fun decryptPlayer(raw: String): String? {
        val playerPos = raw.indexOf("\"player\":{").takeIf { it >= 0 } ?: return null
        val encPos = raw.indexOf("\"enc\":", playerPos).takeIf { it >= 0 } ?: return null
        val encObj = jsonBlock(raw, encPos + "\"enc\":".length) ?: return null

        Regex("\"k\":\"([^\"]+)\"").find(raw, encPos)?.groupValues?.get(1)?.let { parola ->
            runCatching {
                val ciphertext = Regex("\"ciphertext\":\"([^\"]+)\"").find(encObj)?.groupValues?.get(1) ?: return@runCatching null
                val iv = Regex("\"iv\":\"([^\"]+)\"").find(encObj)?.groupValues?.get(1) ?: return@runCatching null
                val salt = Regex("\"salt\":\"([^\"]+)\"").find(encObj)?.groupValues?.get(1) ?: return@runCatching null
                val key = pbkdf2Sha512(parola.toByteArray(Charsets.UTF_8), hexToBytes(salt), 999, 32)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(hexToBytes(iv)))
                String(cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)), Charsets.UTF_8).trim()
            }.getOrNull()?.let { return it }
        }
        return DpRmk.decrypt(encObj)?.trim()
    }

    private fun jsonBlock(s: String, from: Int): String? {
        var i = from
        while (i < s.length && s[i] != '{' && s[i] != '[') {
            if (!s[i].isWhitespace()) return null
            i++
        }
        if (i >= s.length) return null
        val opener = s[i]
        val closer = if (opener == '{') '}' else ']'
        var depth = 0
        while (i < s.length) {
            when (val c = s[i]) {
                '"' -> { i = skipString(s, i + 1); continue }
                opener -> depth++
                closer -> {
                    depth--
                    if (depth == 0) return s.substring(from, i + 1)
                }
            }
            i++
        }
        return null
    }

    private fun skipString(s: String, from: Int): Int {
        var i = from
        while (i < s.length) {
            when (s[i]) {
                '\\' -> i++
                '"' -> return i + 1
            }
            i++
        }
        return i
    }

    private fun pbkdf2Sha512(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(password, "HmacSHA512"))
        val out = ByteArray(dkLen)
        var offset = 0
        var blockIndex = 1
        while (offset < dkLen) {
            mac.update(salt)
            mac.update(
                byteArrayOf(
                    (blockIndex ushr 24).toByte(),
                    (blockIndex ushr 16).toByte(),
                    (blockIndex ushr 8).toByte(),
                    blockIndex.toByte()
                )
            )
            var u = mac.doFinal()
            val t = u.copyOf()
            repeat(iterations - 1) {
                u = mac.doFinal(u)
                for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
            }
            val len = minOf(t.size, dkLen - offset)
            System.arraycopy(t, 0, out, offset, len)
            offset += len
            blockIndex++
        }
        return out
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(clean[i * 2], 16) shl 4) or Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    private fun normalizePlayer(url: String): String {
        val out = url.trim()
        return when {
            out.startsWith("http://") || out.startsWith("https://") -> out
            out.startsWith("//") -> "https:$out"
            out.isBlank() -> out
            else -> "https://$out"
        }
    }

    // ── tiny parsing helpers ──────────────────────────────────────────────

    private fun unescape(html: String): String =
        html.replace("\\\"", "\"").replace("\\\\/", "/")

    private fun firstGroup(text: String, pattern: String): String? =
        Regex(pattern, RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)?.trim()

    private fun groupBlock(text: String, pattern: String): List<String> {
        val block = Regex(pattern, RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)
            ?: return emptyList()
        return listOf(block)
    }
}
