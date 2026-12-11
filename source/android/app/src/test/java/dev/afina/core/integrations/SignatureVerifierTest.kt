package dev.afina.core.integrations

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class SignatureVerifierTest {

    @Test
    fun verifiesEd25519ManifestSignature() {
        val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val encoded = keyPair.public.encoded
        val rawPublic = encoded.copyOfRange(encoded.size - 32, encoded.size)
        val message = """{"manifestVersion":1,"id":"com.example.notes"}""".toByteArray()
        val signature = Signature.getInstance("Ed25519").run {
            initSign(keyPair.private)
            update(message)
            sign()
        }
        assertTrue(
            SignatureVerifier.verify(
                Base64.getEncoder().encodeToString(rawPublic),
                message,
                Base64.getEncoder().encodeToString(signature),
            ),
        )
    }

    @Test
    fun acceptsAnyKeyFromTheRotationList() {
        val first = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val second = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val message = """{"manifestVersion":1,"id":"weather"}""".toByteArray()
        val signature = Signature.getInstance("Ed25519").run {
            initSign(second.private)
            update(message)
            sign()
        }
        val rawFirst = first.public.encoded.copyOfRange(first.public.encoded.size - 32, first.public.encoded.size)
        val rawSecond = second.public.encoded.copyOfRange(second.public.encoded.size - 32, second.public.encoded.size)
        val keys = "# official keys\n" + listOf(rawFirst, rawSecond).joinToString("\n") {
            Base64.getEncoder().encodeToString(it)
        }
        assertTrue(
            SignatureVerifier.verify(
                keys,
                message,
                Base64.getEncoder().encodeToString(signature),
            ),
        )
    }

    @Test
    fun rejectsAnotherKeyAndTamperedManifest() {
        val first = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val second = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val message = """{"id":"com.example.notes"}""".toByteArray()
        val signature = Signature.getInstance("Ed25519").run {
            initSign(first.private)
            update(message)
            sign()
        }
        val rawSecond = second.public.encoded.copyOfRange(second.public.encoded.size - 32, second.public.encoded.size)
        assertFalse(
            SignatureVerifier.verify(
                Base64.getEncoder().encodeToString(rawSecond),
                message,
                Base64.getEncoder().encodeToString(signature),
            ),
        )
        val rawFirst = first.public.encoded.copyOfRange(first.public.encoded.size - 32, first.public.encoded.size)
        assertFalse(
            SignatureVerifier.verify(
                Base64.getEncoder().encodeToString(rawFirst),
                """{"id":"com.example.evil"}""".toByteArray(),
                Base64.getEncoder().encodeToString(signature),
            ),
        )
    }
}
