package dev.afina.core.memory

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

/**
 * Portable, password-encrypted memory archive. Format:
 *
 *   magic "F5CB" | version int | iterations int | salt len int | salt |
 *   iv len int | iv | AES-256-GCM ciphertext
 *
 * The header is authenticated as AAD. PBKDF2-HMAC-SHA256 (210k iterations)
 * derives the key. There is no custom cipher and no device-bound key.
 */
object PortableBackup {
    private val MAGIC = byteArrayOf('F'.code.toByte(), '5'.code.toByte(), 'C'.code.toByte(), 'B'.code.toByte())
    const val VERSION = 1
    const val ITERATIONS = 210_000
    private val rng = SecureRandom()

    fun encrypt(json: String, password: String): ByteArray {
        require(password.length >= 8) { "password must have at least 8 characters" }
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val key = derive(password, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val header = ByteArrayOutputStream().also { bos ->
            DataOutputStream(bos).use { out ->
                out.write(MAGIC); out.writeInt(VERSION); out.writeInt(ITERATIONS)
                out.writeInt(salt.size); out.write(salt)
                out.writeInt(iv.size); out.write(iv)
            }
        }.toByteArray()
        cipher.updateAAD(header)
        val ciphertext = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        return header + ciphertext
    }

    fun decrypt(bytes: ByteArray, password: String): String {
        require(bytes.size > 32) { "archive too short" }
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val magic = ByteArray(4).also { input.readFully(it) }
        require(magic.contentEquals(MAGIC)) { "not a CORE-002 memory archive" }
        val version = input.readInt()
        require(version == VERSION) { "unsupported archive version $version" }
        val iterations = input.readInt()
        require(iterations in 50_000..1_000_000) { "invalid KDF iterations" }
        val salt = ByteArray(input.readInt().also { require(it in 8..64) }).also { input.readFully(it) }
        val iv = ByteArray(input.readInt().also { require(it in 12..32) }).also { input.readFully(it) }
        val headerLen = 4 + 4 + 4 + 4 + salt.size + 4 + iv.size
        val header = bytes.copyOfRange(0, headerLen)
        val ciphertext = bytes.copyOfRange(headerLen, bytes.size)
        val key = derive(password, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(header)
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): javax.crypto.SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
    }
}
