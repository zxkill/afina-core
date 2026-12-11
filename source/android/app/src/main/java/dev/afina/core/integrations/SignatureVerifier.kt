package dev.afina.core.integrations

import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.bouncycastle.jce.provider.BouncyCastleProvider

/**
 * Ed25519 verification for module packages. The public key list is stored in
 * server settings (`registry_public_key`) or the bundled asset, never in the
 * client.
 *
 * A list may contain one key per line. During key rotation the old official
 * key stays trusted while new modules are signed with the next key.
 *
 * Use the bundled provider to verify the same signatures on every supported Android version.
 */
object SignatureVerifier {
    private val provider by lazy { BouncyCastleProvider() }

    private val SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    )

    fun verify(publicKeys: String, message: ByteArray, signatureBase64: String): Boolean {
        if (publicKeys.isBlank() || signatureBase64.isBlank()) return false
        val signature = runCatching {
            Base64.getDecoder().decode(signatureBase64.trim())
        }.getOrNull() ?: return false
        return publicKeys.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .flatMap { it.split(',', ';', ' ').asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .any { verifyOne(it, message, signature) }
    }

    private fun verifyOne(
        publicKeyBase64: String,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        return try {
            val raw = Base64.getDecoder().decode(publicKeyBase64)
            if (raw.size != 32) return false
            val key: PublicKey = KeyFactory.getInstance("Ed25519", provider).generatePublic(
                X509EncodedKeySpec(SPKI_PREFIX + raw),
            )
            val verifier = Signature.getInstance("Ed25519", provider)
            verifier.initVerify(key)
            verifier.update(message)
            verifier.verify(signature)
        } catch (_: Throwable) {
            false
        }
    }
}
