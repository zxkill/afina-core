package dev.afina.core

import android.content.Context
import java.io.File

/**
 * Models are kept outside the APK on the phone:
 *   /sdcard/Android/data/dev.afina.core/files/models/
 *
 * This keeps the diagnostic APK small and makes it possible to replace a model
 * without rebuilding.  The directory is app-private on modern Android; adb can
 * still write to it.
 */
object ModelStore {
    fun root(context: Context): File {
        val external = context.getExternalFilesDir(null)
        val base = external ?: context.filesDir
        return File(base, "models").also { it.mkdirs() }
    }

    fun ttsDir(context: Context, voice: String): File {
        val dir = File(root(context), "tts/piper/$voice")
        dir.mkdirs()
        return dir
    }

    fun sileroLocalDir(context: Context): File =
        File(root(context), "tts/silero-local").also { it.mkdirs() }

    fun ttsModel(context: Context, voice: String): File {
        val dir = ttsDir(context, voice)
        val onnx = dir.listFiles { f -> f.isFile && f.name.endsWith(".onnx") }?.firstOrNull()
        return onnx ?: File(dir, "model.onnx")
    }

    fun ttsTokens(context: Context, voice: String): File = File(ttsDir(context, voice), "tokens.txt")

    fun asrDir(context: Context): File = File(root(context), "asr").also { it.mkdirs() }
    fun speakerDir(context: Context): File = File(root(context), "speaker").also { it.mkdirs() }
    fun audioDir(context: Context): File = File(root(context), "audio").also { it.mkdirs() }
    fun embeddingDir(context: Context): File = File(root(context), "embeddings").also { it.mkdirs() }
}
