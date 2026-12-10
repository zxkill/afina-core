package dev.afina.core.setup

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.afina.core.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
internal data class ReleaseManifest(val schema: Int, val server: CoreRelease)

@Serializable
data class CoreRelease(
    val `package`: String,
    val versionCode: Long,
    val versionName: String,
    val url: String,
    val sha256: String,
    val size: Long,
    val notes: String = "",
) {
    internal fun validate(packageName: String, repository: String) {
        require(`package` == packageName && versionCode > 0) { "Манифест выпущен для другого приложения" }
        require(versionName.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+"))) { "Неверная версия в манифесте" }
        require(url == "https://github.com/$repository/releases/download/v$versionName/AfinaCore-$versionName.apk") {
            "APK находится вне выбранного репозитория"
        }
        require(size in 1..250_000_000L && sha256.matches(Regex("[0-9a-f]{64}"))) { "Неверный размер или SHA-256 APK" }
    }
}

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object Current : UpdateState
    data object NoRelease : UpdateState
    data class Available(val release: CoreRelease) : UpdateState
    data class Downloading(val percent: Int) : UpdateState
    data class Ready(val release: CoreRelease) : UpdateState
    data class Failed(val detail: String) : UpdateState
}

class CoreUpdates(private val context: Context) {
    private val lock = Mutex()
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = _state.asStateFlow()
    val supported = !BuildConfig.DEBUG
    private val repository = BuildConfig.RELEASE_REPOSITORY
    private val apk = File(context.cacheDir, "updates/afina-core.apk")
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun watch() {
        if (!supported) return
        while (true) {
            check()
            delay(60 * 60 * 1000L)
        }
    }

    suspend fun check() = runExclusive {
        if (_state.value is UpdateState.Ready && apk.isFile) return@runExclusive
        _state.value = UpdateState.Checking
        val manifest = try {
            readHttps("https://github.com/$repository/releases/latest/download/manifest.json") {
                val bytes = ByteArray(32 * 1024 + 1)
                var length = 0
                while (length < bytes.size) {
                    val count = it.read(bytes, length, bytes.size - length)
                    if (count < 0) break
                    length += count
                }
                require(length < bytes.size) { "Манифест слишком большой" }
                json.decodeFromString<ReleaseManifest>(bytes.decodeToString(0, length))
            }
        } catch (e: DownloadHttpException) {
            if (e.status != 404) throw e
            _state.value = UpdateState.NoRelease
            return@runExclusive
        }
        require(manifest.schema == 1) { "Неизвестный формат манифеста" }
        val release = manifest.server
        release.validate(context.packageName, repository)
        _state.value = if (release.versionCode > BuildConfig.VERSION_CODE) {
            UpdateState.Available(release)
        } else {
            UpdateState.Current
        }
    }

    suspend fun download() = runExclusive {
        val release = (_state.value as? UpdateState.Available)?.release ?: return@runExclusive
        _state.value = UpdateState.Downloading(0)
        apk.delete()
        try {
            saveVerified(apk, release.size, release.sha256, { readHttps(release.url, it) }) { received ->
                _state.value = UpdateState.Downloading((received * 100 / release.size).toInt())
            }
            verifyApk(release)
            _state.value = UpdateState.Ready(release)
        } finally {
            if (_state.value !is UpdateState.Ready) apk.delete()
        }
    }

    fun openInstaller() {
        val release = (_state.value as? UpdateState.Ready)?.release ?: return
        if (!apk.isFile) {
            _state.value = UpdateState.Available(release)
            return
        }
        val intent = if (!context.packageManager.canRequestPackageInstalls()) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        } else {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(release: CoreRelease) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.absolutePath, flags)) { "Файл не является APK" }
        val current = pm.getPackageInfo(context.packageName, flags)
        require(candidate.packageName == context.packageName &&
            candidate.longVersionCode == release.versionCode &&
            candidate.versionName == release.versionName) { "Версия или пакет APK не совпадает с манифестом" }
        val trusted = current.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        require(trusted.isNotEmpty() && trusted == candidate.signingInfo?.apkContentsSigners?.toSet()) {
            "Подпись APK отличается. Для перехода со старой сборки сделайте резервную копию и установите выпуск с GitHub."
        }
    }

    private suspend fun runExclusive(action: suspend () -> Unit) = withContext(Dispatchers.IO) {
        if (!supported || !lock.tryLock()) return@withContext
        try {
            action()
        } catch (e: CancellationException) {
            _state.value = UpdateState.Idle
            throw e
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(e.message ?: "Проверьте интернет и повторите попытку.")
        } finally {
            lock.unlock()
        }
    }
}
