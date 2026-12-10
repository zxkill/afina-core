package dev.afina.core.setup

import android.content.Context
import dev.afina.core.ModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.zip.ZipFile

sealed interface SpeechPreparation {
    data object Starting : SpeechPreparation
    data class Downloading(val percent: Int) : SpeechPreparation
    data object Loading : SpeechPreparation
    data object Ready : SpeechPreparation
    data class Failed(val detail: String) : SpeechPreparation
}

internal class SpeechModels(private val context: Context) {
    @Serializable
    private data class Manifest(val files: List<Download>, val silero: Silero)

    @Serializable
    private data class Download(val path: String, val url: String, val size: Long, val sha256: String)

    @Serializable
    private data class Silero(val url: String, val size: Long, val sha256: String, val files: List<ZipModel>)

    @Serializable
    private data class ZipModel(val path: String, val entry: String, val size: Long, val sha256: String)

    private val _state = MutableStateFlow<SpeechPreparation>(SpeechPreparation.Starting)
    val state = _state.asStateFlow()

    suspend fun prepare(load: suspend () -> Boolean) = withContext(Dispatchers.IO) {
        val downloadFailure = try {
            downloadMissing()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "Не удалось скачать речевые модели"
        }
        _state.value = SpeechPreparation.Loading
        _state.value = when {
            load() && downloadFailure == null -> SpeechPreparation.Ready
            else -> SpeechPreparation.Failed(downloadFailure ?: "Речевой движок не загрузился. Подробности в разделе «Речь и голос».")
        }
    }

    private suspend fun downloadMissing() {
        val manifest = context.assets.open("speech-models.json").bufferedReader().use {
            Json.decodeFromString<Manifest>(it.readText())
        }
        val root = ModelStore.root(context)
        // Keep working models supplied by existing installations.
        val files = manifest.files.filterNot { File(root, it.path).length() > 0 }
        val silero = manifest.silero
        val zipModels = silero.files.filterNot { File(root, it.path).length() > 0 }
        val zipSize = if (zipModels.isEmpty()) 0L else silero.size
        val total = files.sumOf { it.size } + zipSize
        if (total == 0L) return
        val requiredSpace = total + zipModels.sumOf { it.size }
        check(root.usableSpace >= requiredSpace) {
            "Освободите место для речевых моделей: нужно ещё ${(requiredSpace - root.usableSpace) / 1_000_000 + 1} МБ."
        }
        var completed = 0L
        fun report(received: Long) {
            _state.value = SpeechPreparation.Downloading(((completed + received) * 100 / total).toInt())
        }
        report(0)
        for (file in files) {
            saveVerified(File(root, file.path), file.size, file.sha256, { readHttps(file.url, it) }, ::report)
            completed += file.size
        }
        if (zipModels.isNotEmpty()) {
            val archive = File(root, ".ruvoice-download")
            try {
                saveVerified(archive, silero.size, silero.sha256, { readHttps(silero.url, it) }, ::report)
                ZipFile(archive).use { zip ->
                    for (file in zipModels) {
                        saveVerified(File(root, file.path), file.size, file.sha256, { save ->
                            val entry = checkNotNull(zip.getEntry(file.entry))
                            zip.getInputStream(entry).use(save)
                        })
                    }
                }
            } finally {
                archive.delete()
            }
        }
    }
}
