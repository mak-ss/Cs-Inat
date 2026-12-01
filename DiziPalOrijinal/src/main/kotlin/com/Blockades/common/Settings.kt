package com.Blockades.common

/**
 * DiziPal.kt içindeki Settings çağrılarını karşılamak için basit stub.
 * Tüm filtreler devre dışı — her satır/kalite/altyazı kabul edilir.
 */
object Settings {
    fun rowEnabled(name: String): Boolean = true
    fun qualityAllowed(quality: Int): Boolean = true
    fun subtitleAllowed(lang: String): Boolean = true
}
