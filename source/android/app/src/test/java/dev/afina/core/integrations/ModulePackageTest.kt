package dev.afina.core.integrations

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModulePackageTest {
    @Test
    fun signedManifestBindsTheExactDex() {
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(keys.public.encoded.takeLast(32).toByteArray())
        val code = "dex fixture".toByteArray()
        val manifest = TimeModule().manifest.copy(
            id = "weather", type = "dex", official = true, sdkVersion = 1,
            entryPoint = "dev.afina.modules.weather.EntryPoint", dexSha256 = sha256(code),
        )
        val json = ModuleManifests.toJson(manifest).toString().toByteArray()
        val signature = Signature.getInstance("Ed25519").apply {
            initSign(keys.private)
            update(json)
        }.sign()
        val bundle = readPackage(zip(
            "manifest.json" to json,
            "manifest.sig" to Base64.getEncoder().encode(signature),
            "classes.dex" to code,
        ))

        assertArrayEquals(code, verifyModuleDex(manifest, bundle, publicKey))
        assertThrows(IllegalArgumentException::class.java) {
            verifyModuleDex(manifest, bundle.copy(dex = "tampered".toByteArray()), publicKey)
        }
        assertThrows(IllegalArgumentException::class.java) {
            verifyModuleDex(manifest, bundle.copy(signature = null), publicKey)
        }
        assertThrows(IllegalArgumentException::class.java) {
            verifyModuleDex(manifest.copy(version = "9.0.0"), bundle, publicKey)
        }
    }

    @Test
    fun rejectsAmbiguousOrOversizedPackages() {
        val json = "{}".toByteArray()
        assertThrows(IllegalArgumentException::class.java) {
            readPackage(zip("manifest.json" to json, "nested/manifest.json" to json))
        }
        assertThrows(IllegalArgumentException::class.java) {
            readPackage(zip("manifest.json" to json, "ignored" to ByteArray(MAX_PACKAGE_BYTES)))
        }
    }

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { output ->
            for ((name, data) in files) {
                output.putNextEntry(ZipEntry(name))
                output.write(data)
                output.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}
