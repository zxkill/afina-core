package dev.afina.core.observability

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * JSONL logs with size rotation. Personal content, PINs, bearer tokens and API
 * keys are never passed to this logger. Fields are explicitly constructed at
 * call sites; this class also masks values for suspicious key names.
 */
class StructuredLog(context: Context, private val metrics: MetricsRegistry) {
    private val dir = File(context.filesDir, "logs").apply { mkdirs() }
    private val file = File(dir, "core.jsonl")
    private val errorFile = File(dir, "errors.jsonl")
    /** Privacy-safe technical events are mirrored for adb diagnostics on a release build. */
    private val externalDir = context.getExternalFilesDir("logs")
    private val externalFile: File? = externalDir?.let { File(it, "core.jsonl") }
    private val externalErrorFile: File? = externalDir?.let { File(it, "errors.jsonl") }
    private val lock = Any()
    private val errors = ErrorRing()
    private val json = Json { encodeDefaults = true }
    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun info(event: String, fields: Map<String, Any?> = emptyMap(), requestId: String? = null) =
        write(file, "INFO", event, fields, requestId, null)

    fun warn(event: String, fields: Map<String, Any?> = emptyMap(), requestId: String? = null) =
        write(file, "WARN", event, fields, requestId, null)

    fun error(event: String, error: Throwable? = null, fields: Map<String, Any?> = emptyMap(), requestId: String? = null) {
        val message = error?.let { "${it.javaClass.simpleName}: ${it.message}" }
        errors.add("${iso.format(Date())} $event $message")
        write(file, "ERROR", event, fields, requestId, message)
        write(errorFile, "ERROR", event, fields, requestId, message)
        metrics.inc("log.errors")
    }

    fun errorMessages(): List<String> = errors.snapshot()

    fun logFile(): File = file
    fun errorLogFile(): File = errorFile
    fun externalLogFile(): File? = externalFile

    private fun write(target: File, level: String, event: String, fields: Map<String, Any?>,
                      requestId: String?, error: String?) {
        synchronized(lock) {
            val obj = buildJsonObject {
                put("ts", iso.format(Date()))
                put("level", level)
                put("event", event)
                if (requestId != null) put("requestId", requestId)
                if (error != null) put("error", error)
                for ((k, v) in fields) {
                    if (k.lowercase() in SECRET_KEYS) continue
                    put(k, primitive(v))
                }
            }
            val line = json.encodeToString(JsonObject.serializer(), obj)
            appendLine(target, line)
            val mirror = if (target == errorFile) externalErrorFile else externalFile
            if (mirror != null && mirror != target) appendLine(mirror, line)
        }
    }

    private fun appendLine(target: File, line: String) {
        target.parentFile?.mkdirs()
        rotateIfNeeded(target)
        FileWriter(target, Charsets.UTF_8, true).use { it.append(line).append('\n') }
    }

    private fun primitive(v: Any?): JsonPrimitive = when (v) {
        null -> JsonPrimitive("null")
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString().take(500))
    }

    private fun rotateIfNeeded(target: File) {
        if (target.length() < 5L * 1024 * 1024) return
        val old = File(target.parentFile, target.name + ".1")
        if (old.exists()) old.delete()
        target.renameTo(old)
    }

    companion object {
        private val SECRET_KEYS = setOf(
            "token", "authorization", "pin", "apikey", "api_key", "secret",
            "password", "keystore", "content", "prompt", "response", "transcript",
        )
    }
}
