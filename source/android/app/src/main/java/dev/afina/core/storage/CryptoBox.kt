package dev.afina.core.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Envelope encryption: the long-lived AES-256 key lives in Android Keystore
 * and wraps a random data-encryption key (DEK) stored in app-private files.
 * Bulk field encryption uses the in-memory DEK, which avoids one Keystore
 * operation per row (retrieval over hundreds of memories must stay fast).
 * Keystore-wrapped legacy payloads remain decryptable.
 */
class CryptoBox(private val context: Context) {
    private val alias = "afina_core_master_v1"
    private val keyStore: KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val dekFile = File(context.filesDir, "dek.v1")
    private val dek: SecretKey by lazy { loadOrCreateDek() }

    private fun key(): SecretKey {
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun loadOrCreateDek(): SecretKey {
        if (dekFile.isFile) {
            val raw = try { decryptLegacy(dekFile.readBytes()) } catch (_: Throwable) { null }
            if (raw != null && raw.size == 32) return SecretKeySpec(raw, "AES")
            // Wrapped DEK is unreadable (e.g. Keystore reset). Move it aside
            // instead of silently making old ciphertext look like plaintext.
            val quarantine = File(context.filesDir, "dek.v1.unreadable.${System.currentTimeMillis()}")
            dekFile.renameTo(quarantine)
        }
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val wrapped = encryptLegacy(raw)
        val tmp = File(context.filesDir, "dek.v1.tmp")
        tmp.writeBytes(wrapped)
        if (!tmp.renameTo(dekFile)) {
            dekFile.writeBytes(wrapped)
            tmp.delete()
        }
        return SecretKeySpec(raw, "AES")
    }

    fun encrypt(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, dek)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(bytes)
        return ByteArray(4 + iv.size + ciphertext.size).also { out ->
            out[0] = MARKER
            out[1] = 0xE2.toByte()
            out[2] = 2
            out[3] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 4, iv.size)
            System.arraycopy(ciphertext, 0, out, 4 + iv.size, ciphertext.size)
        }
    }

    fun decrypt(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty()) { "empty ciphertext" }
        if ((payload[0].toInt() and 0xff) == (MARKER.toInt() and 0xff)) {
            require(payload.size > 4) { "bad ciphertext" }
            val ivSize = payload[3].toInt() and 0xff
            require(payload.size > 4 + ivSize) { "bad ciphertext" }
            val iv = payload.copyOfRange(4, 4 + ivSize)
            val ciphertext = payload.copyOfRange(4 + ivSize, payload.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(128, iv))
            return cipher.doFinal(ciphertext)
        }
        return decryptLegacy(payload)
    }

    private fun encryptLegacy(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(bytes)
        return ByteArray(1 + iv.size + ciphertext.size).also { out ->
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)
        }
    }

    private fun decryptLegacy(payload: ByteArray): ByteArray {
        val ivSize = payload[0].toInt() and 0xff
        require(payload.size > 1 + ivSize) { "bad ciphertext" }
        val iv = payload.copyOfRange(1, 1 + ivSize)
        val ciphertext = payload.copyOfRange(1 + ivSize, payload.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    fun encryptString(s: String): String = Base64.getEncoder().encodeToString(encrypt(s.toByteArray(Charsets.UTF_8)))
    fun decryptString(s: String): String = String(decrypt(Base64.getDecoder().decode(s)), Charsets.UTF_8)

    private companion object {
        const val MARKER = 0xF5.toByte()
    }
}
