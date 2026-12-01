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

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun yakala(url: String, timeoutMs: Long = 25000L): String? {
        val ctx = WebViewVekili.getContext()
        if (ctx == null) {
            Log.e("DiziPal", "WebViewIframeYakalayici: Context yok!")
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
                            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                Log.d("DiziPal", "WebView onPageStarted: $url")
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                Log.d("DiziPal", "WebView onPageFinished: $url")

                                // 3 sn sonra HTML dökümü al ve teşhis et
                                handler.postDelayed({
                                    view?.evaluateJavascript(
                                        """
                                        (function(){
                                            var out = {};
                                            out.url = location.href;
                                            out.title = document.title;
                                            out.len = document.documentElement.outerHTML.length;
                                            out.htmlHead = document.documentElement.outerHTML.substring(0, 800);

                                            // iframe ara (tüm document + shadow root'lar)
                                            var iframes = document.querySelectorAll('iframe');
                                            out.iframeCount = iframes.length;
                                            if (iframes.length > 0) {
                                                out.firstIframe = iframes[0].src || iframes[0].getAttribute('data-src') || '';
                                            }

                                            // video etiketi var mı?
                                            var videos = document.querySelectorAll('video');
                                            out.videoCount = videos.length;
                                            if (videos.length > 0) {
                                                out.firstVideoSrc = videos[0].src || (videos[0].querySelector('source') ? videos[0].querySelector('source').src : '');
                                            }

                                            // NP_CONFIG / benzeri değişkenler
                                            out.hasNP = typeof window.NP_CONFIG !== 'undefined';
                                            out.hasPlayer = typeof window.player !== 'undefined';
                                            out.hasVideoData = typeof window.videoData !== 'undefined';

                                            // script içinde dplayer / nm.php / m3u8 ara
                                            var scripts = document.querySelectorAll('script');
                                            for (var i=0;i<scripts.length;i++){
                                                var t = scripts[i].textContent || '';
                                                var m1 = t.match(/https?:\/\/[^"']*dplayer[^"']*/);
                                                if (m1) { out.scriptDplayer = m1[0]; break; }
                                                var m2 = t.match(/https?:\/\/[^"']*\.m3u8[^"']*/);
                                                if (m2) { out.scriptM3u8 = m2[0]; break; }
                                                var m3 = t.match(/https?:\/\/[^"']*\/nm\.php[^"']*/);
                                                if (m3) { out.scriptNmPhp = m3[0]; break; }
                                            }
                                            return JSON.stringify(out);
                                        })()
                                        """.trimIndent()
                                    ) { value ->
                                        val json = value?.trim('"')
                                            ?.replace("\\u003C", "<")
                                            ?.replace("\\u003E", ">")
                                            ?.replace("\\/", "/")
                                            ?.replace("\\\"", "\"")
                                            ?.replace("\\n", "\n")

                                        Log.d("DiziPal", "WebView DIAG: $json")

                                        // Sonuç varsa çıkar
                                        try {
                                            val obj = org.json.JSONObject(json ?: "{}")
                                            var found: String? = null
                                            if (obj.optString("firstIframe").isNotEmpty()) {
                                                found = obj.optString("firstIframe")
                                            } else if (obj.optString("firstVideoSrc").isNotEmpty()) {
                                                found = obj.optString("firstVideoSrc")
                                            } else if (obj.optString("scriptDplayer").isNotEmpty()) {
                                                found = obj.optString("scriptDplayer")
                                            } else if (obj.optString("scriptM3u8").isNotEmpty()) {
                                                found = obj.optString("scriptM3u8")
                                            } else if (obj.optString("scriptNmPhp").isNotEmpty()) {
                                                found = obj.optString("scriptNmPhp")
                                            }
                                            if (!found.isNullOrBlank()) {
                                                Log.d("DiziPal", "WebView iframe/URL yakalandı: $found")
                                            }
                                            bitir(found)
                                        } catch (e: Exception) {
                                            Log.e("DiziPal", "DIAG parse hatası: ${e.message}")
                                            bitir(null)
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
