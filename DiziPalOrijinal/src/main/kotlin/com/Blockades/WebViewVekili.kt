package com.Blockades

import android.content.Context

object WebViewVekili {
    private var appContext: Context? = null

    fun kur(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun getContext(): Context? = appContext
}
