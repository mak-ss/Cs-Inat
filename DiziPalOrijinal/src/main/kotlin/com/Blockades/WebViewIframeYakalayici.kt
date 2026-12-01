package com.Blockades

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

object WebViewIframeYakalayici {

    /**
     * Verilen URL'i WebView'de açar, JavaScript'in çalışmasını bekler,
     * oluşan ilk <iframe>'in src'sini (veya script içindeki dplayer URL'ini) döndürür.
     * Bulamazsa null döner.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun yakala(url: String, timeoutMs: Long = 20000L): String? {
        val ctx = WebViewVekili.getContext()
        if (ctx == null) {
            Log.e("DiziPal", "WebViewIframeYakalayici: Context yok! (Plugin load edilmemiş?)")
            return null
        }

        return suspendCancellableCoroutine { cont ->
            var finished = false
            var webView: WebView? = null
            val handler = Handler(Looper.getMainLooper())

            fun bitir(result: String?) {
                if (finished) return
                finished = true
                handler.post {
                    try { webView?.stopLoading(); webView?.destroy() } catch (_: Exception) {}
                    if (cont.isActive) cont.resume(result)
                }
            }

            handler.post {
                try {
                    webView = WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.loadsImagesAutomatically = false
                        settings.userAgentString =
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                // JS'in iframe oluşturmasını bekle
                                handler.postDelayed({
                                    view?.evaluateJavascript(
                                        """
                                        (function(){
                                            var f = document.querySelector('iframe');
                                            if (f && f.src) return f.src;
                                            var scripts = document.querySelectorAll('script');
                                            for (var i=0;i<scripts.length;i++){
                                                var t = scripts[i].textContent || '';
                                                var m = t.match(/https?:\/\/[^"']*dplayer[^"']*/);
                                                if (m) return m[0];
                                            }
                                            return '';
                                        })()
                                        """.trimIndent()
                                    ) { value ->
                                        val src = value?.trim('"')?.takeIf {
                                            it.isNotEmpty() && it != "null" && it.startsWith("http")
                                        }
                                        if (src != null) {
                                            Log.d("DiziPal", "WebView iframe yakalandı: $src")
                                            bitir(src)
                                        }
                                    }
                                }, 3000)
                            }
                        }
                        loadUrl(url)
                    }
                } catch (e: Exception) {
                    Log.e("DiziPal", "WebView oluşturma hatası: ${e.message}")
                    bitir(null)
                }
            }

            handler.postDelayed({ bitir(null) }, timeoutMs)

            cont.invokeOnCancellation {
                finished = true
                handler.post { try { webView?.stopLoading(); webView?.destroy() } catch (_: Exception) {} }
            }
        }
    }
}
