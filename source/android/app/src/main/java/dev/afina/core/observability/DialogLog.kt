package dev.afina.core.observability

import dev.afina.core.model.CoreRequest
import dev.afina.core.model.CoreResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileWriter
import java.time.Instant

/**
 * Local JSONL log of assistant dialogue turns for later analysis. It lives in
 * app-specific external storage so the owner can pull it with adb without root;
 * conversations remain on the device and are never uploaded by the core.
 */
@Serializable
data class DialogLogEntry(
    val ts: String,
    val kind: String = "turn",
    val requestId: String = "",
    val sessionId: String? = null,
    val userId: String? = null,
    val origin: String = "",
    val inputType: String = "",
    val route: String = "",
    val skillId: String? = null,
    val request: String = "",
    val reply: String = "",
    val displayText: String? = null,
    val confirmationPrompt: String? = null,
    val status: String = "",
    val errorCode: String? = null,
    val confirmationId: String? = null,
    val approved: Boolean? = null,
)

class DialogLog(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxBytes: Long = MAX_BYTES,
) {
    private val lock = Any()
    private val json = Json { encodeDefaults = true; explicitNulls = false }
    private val file = File(dir, FILE_NAME)

    fun logFile(): File = file

    fun record(entry: DialogLogEntry) {
        synchronized(lock) {
            dir.mkdirs()
            rotateIfNeeded()
            val stamped = entry.copy(ts = Instant.ofEpochMilli(clock()).toString())
            FileWriter(file, Charsets.UTF_8, true).use {
                it.append(json.encodeToString(stamped)).append('\n')
            }
        }
    }

    fun recordTurn(request: CoreRequest, result: CoreResult) {
        record(DialogLogEntry(
            ts = "",
            kind = "turn",
            requestId = request.requestId,
            sessionId = request.sessionId ?: result.sessionId,
            userId = request.effectiveUserId ?: result.effectiveUserId,
            origin = request.origin,
            inputType = request.inputType.name,
            route = result.route.orEmpty(),
            skillId = result.skillId,
            request = request.content,
            reply = result.text.orEmpty(),
            displayText = result.displayText,
            confirmationPrompt = result.confirmationPrompt,
            status = result.status.name,
            errorCode = result.error?.code,
        ))
    }

    fun recordConfirm(confirmationId: String, approved: Boolean, result: CoreResult) {
        record(DialogLogEntry(
            ts = "",
            kind = "confirm",
            requestId = result.requestId,
            sessionId = result.sessionId,
            userId = result.effectiveUserId,
            origin = "confirm",
            request = if (approved) "подтверждено" else "отменено",
            reply = result.text.orEmpty(),
            displayText = result.displayText,
            status = result.status.name,
            errorCode = result.error?.code,
            confirmationId = confirmationId,
            approved = approved,
        ))
    }

    private fun rotateIfNeeded() {
        if (maxBytes <= 0 || file.length() < maxBytes) return
        val old = File(dir, FILE_NAME + ".1")
        if (old.exists()) old.delete()
        file.renameTo(old)
    }

    companion object {
        const val FILE_NAME = "dialog.jsonl"
        const val MAX_BYTES = 5L * 1024 * 1024
    }
}
