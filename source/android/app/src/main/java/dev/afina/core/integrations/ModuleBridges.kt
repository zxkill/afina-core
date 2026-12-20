package dev.afina.core.integrations

/**
 * Additive SDK v1 host bridges (Core 0.7.32). Modules never talk to each other
 * directly: the core routes a module-originated diary note or initiative to the
 * registered module that implements the matching capability, after checking
 * that the target module is enabled for the user.
 */
interface ModuleDiaryBridge {
    /** Append an episode to the user's chronicle/diary on behalf of a module. */
    fun recordEvent(
        userId: String,
        title: String,
        content: String,
        sourceRef: String,
        kind: String = "research_finding",
        eventAt: Long = System.currentTimeMillis(),
        dedupKey: String = "",
    ): String? = null

    /** Retract all chronicle episodes produced by a module for [sourceRef]. */
    fun retractSource(userId: String, sourceRef: String): Int = 0
}

object UnavailableModuleDiaryBridge : ModuleDiaryBridge

interface ModuleInitiativeBridge {
    /** Queue a free-form initiative topic with provenance [sourceRef]. */
    fun queueInitiative(
        userId: String,
        topic: String,
        reason: String,
        sourceRef: String,
        priority: Int = 3,
    ): String? = null

    /** Close queued/awaiting initiatives that came from [sourceRef]. */
    fun closeInitiativesBySource(userId: String, sourceRef: String): Int = 0
}

object UnavailableModuleInitiativeBridge : ModuleInitiativeBridge

/**
 * Additive SDK v1 host bridge (Core 0.7.33): a module can read a bounded list
 * of memory observations that memory policy already allows for the cloud/LLM
 * purpose. Secrets and excluded/private records are filtered by the memory
 * module before anything is returned; the core only routes the call.
 */
interface ModuleObservationBridge {
    fun recentObservations(userId: String, purpose: String, limit: Int): List<String> = emptyList()
}

object UnavailableModuleObservationBridge : ModuleObservationBridge

/**
 * Additive SDK bridge (Core 0.8.1): an idempotent handoff from a strategy
 * agreement to one personal project owned by the projects module. The target
 * module remains the owner of its state and permission boundary.
 */
interface ModuleProjectBridge {
    fun handoffProject(
        userId: String,
        handoffId: String,
        title: String,
        goal: String,
        constraints: List<String>,
        deadlineAt: Long?,
        budgetLimit: Int?,
        facts: Map<String, String>,
    ): String? = null
}

object UnavailableModuleProjectBridge : ModuleProjectBridge

/** Generic platform state for avatar/room rendering: lip envelope + expression cue. */
data class VisualSpeechState(
    val speaking: Boolean = false,
    val mouthOpen: Float = 0f,
    val expression: String = "neutral",
    val gesture: String = "",
    val blink: Float = 0f,
)

/** Module-owned vector scene plus local visibility flags for the platform renderer. */
data class VisualFrame(
    val sceneJson: String,
    val visible: Boolean = true,
    val staticMode: Boolean = false,
    val reducedMotion: Boolean = false,
    val title: String = "",
    val styleId: String = "",
)

/**
 * Additive SDK v1 capability (Core 0.9.0): a module owns visual styling/room
 * content and privacy filtering, while the core owns the generic vector
 * renderer and local device visibility. Frames must never contain secrets.
 */
interface ModuleVisualBridge {
    fun visualFrame(userId: String, deviceId: String, speech: VisualSpeechState): VisualFrame? = null
}

/**
 * Core-verified viewer/device context for a visual frame request.
 * [trustedPrivate] is true only for the unlocked local screen of the signed-in
 * owner; a shared/unknown screen or untrusted device is never private.
 */
data class VisualFrameRequest(
    val userId: String,
    val deviceId: String,
    val localDeviceId: String,
    val trustedPrivate: Boolean = false,
    val speech: VisualSpeechState = VisualSpeechState(),
)

/**
 * Additive SDK v1 capability (Core 0.9.0): context-aware visual provider.
 * Core prefers this interface over [ModuleVisualBridge] and passes the verified
 * viewer/local-device context; legacy [ModuleVisualBridge] is called only for
 * verified private local screens.
 */
interface ModuleVisualBridgeContext {
    fun visualFrame(request: VisualFrameRequest): VisualFrame? = null
}

object UnavailableModuleVisualBridge : ModuleVisualBridge

internal data class VisualFrameAccess(
    val userId: String,
    val deviceId: String,
    val localDeviceId: String,
    val trustedPrivate: Boolean,
)

/** Resolve the only context in which a visual frame may be requested. */
internal fun resolveVisualFrameAccess(
    requestedUserId: String,
    requestedDeviceId: String,
    currentUserId: String?,
    localDeviceId: String?,
    locked: Boolean,
    localMode: String,
    moduleEnabled: Boolean,
): VisualFrameAccess? {
    if (locked || !moduleEnabled) return null
    val actualUser = currentUserId?.takeIf { it.isNotBlank() } ?: return null
    val localDevice = localDeviceId?.takeIf { it.isNotBlank() } ?: return null
    if (requestedUserId.isBlank() || requestedUserId != actualUser) return null
    if (requestedDeviceId.isBlank()) return null
    if (localMode == "hidden") return null
    return VisualFrameAccess(
        userId = actualUser,
        deviceId = requestedDeviceId,
        localDeviceId = localDevice,
        trustedPrivate = requestedDeviceId == localDevice,
    )
}
