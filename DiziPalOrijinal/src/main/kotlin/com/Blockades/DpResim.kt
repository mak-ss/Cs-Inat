package com.Blockades

import org.jsoup.nodes.Element

/**
 * Shared poster helper used by DiziPal and other Blockades plugins.
 *
 * DiziPal's current theme puts posters on <img src|data-src|srcset> inside cards,
 * and episode cards use an empty overlay <a class="ecl"> whose sibling (parent div)
 * holds the img. This helper handles all of these shapes.
 */
object DpResim {
    fun kart(card: Element): String? {
        val scope = if (card.selectFirst("img") != null) card else (card.parent() ?: card)

        val img = scope.selectFirst("img")
        if (img != null) {
            val srcset = img.attr("srcset").ifBlank { img.attr("data-srcset") }
            if (srcset.isNotBlank()) {
                srcset.split(",")
                    .map { it.trim().substringBefore(" ").trim() }
                    .lastOrNull { it.isNotBlank() && !it.startsWith("data:") }
                    ?.let { return absolute(it) }
            }
            for (attr in listOf("src", "data-src", "data-original", "data-lazy-src", "data-image")) {
                val v = img.attr(attr).trim()
                if (v.isNotBlank() && !v.startsWith("data:")) return absolute(v)
            }
        }

        scope.selectFirst("source[srcset], source[data-srcset]")?.let { src ->
            val v = src.attr("srcset").ifBlank { src.attr("data-srcset") }.trim()
            if (v.isNotBlank()) return absolute(v.substringBefore(" ").trim())
        }

        val bg = scope.attr("style") + " " +
            (scope.selectFirst("[style*=background-image]")?.attr("style") ?: "")
        Regex("""url\(['"]?([^'")]+)['"]?\)""").find(bg)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?.let { return absolute(it) }

        return null
    }

    private fun absolute(u: String): String {
        val s = u.trim()
        return when {
            s.startsWith("http://") || s.startsWith("https://") -> s
            s.startsWith("//") -> "https:$s"
            s.startsWith("/") -> "https://dizipal1600.com$s"
            else -> "https://dizipal1600.com/$s"
        }
    }
}
