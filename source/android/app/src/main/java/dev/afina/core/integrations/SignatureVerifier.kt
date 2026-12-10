package dev.afina.core.integrations

import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.bouncycastle.jce.provider.BouncyCastleProvider

/**
 * Ed25519 verification for module packages. The public key is stored in server
 * settings (`registry_public_key`) and never in the client.
 *
 * Use the bundled provider to verify the same signatures on every supported Android version.
 */
object SignatureVerifier {
    private val provider by lazy { BouncyCastleProvider() }

    private val SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    )

    fun verify(publicKeyBase64: String, message: ByteArray, signatureBase64: String): Boolean {
        if (publicKeyBase64.isBlank() || signatureBase64.isBlank()) return false
        return try {
            val raw = Base64.getDecoder().decode(publicKeyBase64.trim())
            if (raw.size != 32) return false
            val key: PublicKey = KeyFactory.getInstance("Ed25519", provider).generatePublic(
                X509EncodedKeySpec(SPKI_PREFIX + raw),
            )
            val signature = Base64.getDecoder().decode(signatureBase64.trim())
            val verifier = Signature.getInstance("Ed25519", provider)
            verifier.initVerify(key)
            verifier.update(message)
            verifier.verify(signature)
        } catch (_: Throwable) {
            false
        }
    }
}
