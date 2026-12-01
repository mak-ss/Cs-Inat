package com.Blockades.common

import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * PBKDF2-HMAC-SHA512(999 iter) + AES-256-CBC çözümü.
 * DiziPal oynatıcı adresini (`enc` bloğu) çözer.
 */
fun pbkdf2AesCbcDecrypt(
    cipherText: ByteArray,
    passphrase: String,
    saltHex: String,
    ivHex: String,
): String? {
    return try {
        val salt = saltHex.hexToBytes()
        val iv = ivHex.hexToBytes()
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 999, 256)
        val secretKey = factory.generateSecret(spec)
        val secret = SecretKeySpec(secretKey.encoded, "AES")
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, secret, IvParameterSpec(iv))
        String(cipher.doFinal(cipherText), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}

private fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Hex çift uzunlukta olmalı" }
    return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/**
 * pichiveSign — CDN imza fonksiyonu.
 * Şu an kimlik döndürür; site imza istemeye başlarsa buraya eklenecek.
 */
fun pichiveSign(html: String, url: String): String = url
