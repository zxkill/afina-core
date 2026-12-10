package dev.afina.core.setup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ArtifactVerificationTest {
    @get:Rule val folder = TemporaryFolder()

    private val payload = "abc".toByteArray()
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val release = CoreRelease(
        "dev.afina.core", 40, "3.8.0",
        "https://github.com/zxkill/afina-core/releases/download/v3.8.0/AfinaCore-3.8.0.apk",
        hash, 3,
    )

    @Test
    fun persistsOnlyVerifiedFiles() = runBlocking {
        val target = File(folder.root, "artifact")
        val transfer: ((java.io.InputStream) -> Unit) -> Unit = { it(payload.inputStream()) }
        assertTrue(runCatching { saveVerified(target, 4, hash, transfer) }.isFailure)
        assertTrue(runCatching { saveVerified(target, 3, "0".repeat(64), transfer) }.isFailure)
        assertFalse(target.exists())
        assertTrue(folder.root.listFiles()!!.isEmpty())
        saveVerified(target, 3, hash, transfer)
        assertArrayEquals(payload, target.readBytes())
    }

    @Test
    fun manifestBindsTheArtifactToPackageRepositoryAndVersion() {
        release.validate("dev.afina.core", "zxkill/afina-core")
        assertTrue(runCatching { release.validate("dev.afina.core.e2e", "zxkill/afina-core") }.isFailure)
        assertTrue(runCatching { release.validate("dev.afina.core", "someone/afina-core") }.isFailure)
        assertTrue(runCatching {
            release.copy(versionName = "3.8.1").validate("dev.afina.core", "zxkill/afina-core")
        }.isFailure)
    }
}
