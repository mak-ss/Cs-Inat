package com.Blockades

import android.content.Context

/**
 * Plugin load sırasında verilen Context'i saklar.
 * WebView oluşturmak için kullanılır.
 */
object WebViewVekili {
    private var appContext: Context? = null

    fun kur(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun getContext(): Context? = appContext
}
