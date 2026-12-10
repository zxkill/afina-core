package dev.afina.core.wake

enum class WakeState {
    OFF,
    LISTENING,
    TRIGGERED,
    COMMAND,
    THINKING,
    SPEAKING,
    FOLLOW_UP,
    MUTED,
    ERROR,
}

data class WakeStatus(
    val state: WakeState = WakeState.OFF,
    val listening: Boolean = false,
    val muted: Boolean = false,
    val triggers: Long = 0,
    val phraseRejects: Long = 0,
    val voiceRejects: Long = 0,
    val errors: Long = 0,
    val lastPhrase: String = "",
    val lastScore: Float = 0f,
    val lastIdentity: String = "",
    val lastIdentityScore: Float = -99f,
    val lastIdentityMargin: Float = 0f,
    val lastError: String = "",
    val lastLatencyMs: Double = 0.0,
)

data class PinPrompt(
    val id: String,
    val title: String,
    val command: String,
    val error: String? = null,
    val verifying: Boolean = false,
    val expiresAt: Long = 0,
)
