package dev.afina.core.model

import kotlinx.serialization.Serializable

/**
 * Unified device stage. It is independent of any open screen and is written by
 * the wake loop, the HTTP query paths and the timer card.
 */
@Serializable
enum class ServerStage {
    IDLE,
    WAKE,
    LISTENING,
    THINKING,
    TOOL,
    SPEAKING,
    CONFIRM,
    ERROR,
    CANCELLED,
}

/**
 * Snapshot of the device state published through `/v1/server/state` and the
 * admin `/ws/device` connection. Personal text is kept on the device and is
 * only readable by an admin token.
 */
@Serializable
data class ServerState(
    val stage: ServerStage = ServerStage.IDLE,
    val since: Long = System.currentTimeMillis(),
    val lastPhrase: String = "",
    val lastReply: String = "",
    val activeTool: String = "",
    val errorCode: String = "",
    /** Normalized microphone level for the listening indicator (0..1). */
    val micLevel: Float = 0f,
    /** Normalized TTS level for the speaking indicator (0..1). */
    val ttsLevel: Float = 0f,
)

/**
 * Minimal local timer used by the stage-A dashboard. Stage B replaces it with
 * the full server alarm/timer scheduler; it deliberately does not ring.
 */
@Serializable
data class QuickTimerState(
    val id: String = "",
    val label: String = "Таймер",
    val durationMs: Long = 0,
    val endsAt: Long = 0,
    val remainingMs: Long = 0,
    val paused: Boolean = false,
    val status: String = "idle",
)
