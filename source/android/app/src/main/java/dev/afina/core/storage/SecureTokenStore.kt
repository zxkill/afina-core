package dev.afina.core.storage

import android.content.Context

/** Encrypted-at-rest client token storage (Android Keystore AES-GCM). */
class SecureTokenStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("core_client_tokens", Context.MODE_PRIVATE)
    private val crypto = CryptoBox(context.applicationContext)

    fun put(key: String, value: String) {
        prefs.edit().putString(key, crypto.encryptString(value)).apply()
    }

    fun get(key: String): String? = prefs.getString(key, null)?.let {
        try { crypto.decryptString(it) } catch (_: Throwable) { null }
    }

    fun remove(key: String) { prefs.edit().remove(key).apply() }
    fun clear() { prefs.edit().clear().apply() }
}
