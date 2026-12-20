package dev.afina.core.app

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Debug
import android.os.SystemClock
import dev.afina.core.TlsProxy
import dev.afina.core.events.EventBus
import dev.afina.core.llm.LlmGateway
import dev.afina.core.model.*
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.observability.RequestTraceStore
import dev.afina.core.observability.StructuredLog
import dev.afina.core.orchestrator.RequestOrchestrator
import dev.afina.core.router.IntentRouter
import dev.afina.core.router.RoutingEvaluator
import dev.afina.core.scheduler.TaskScheduler
import dev.afina.core.security.AuthService
import dev.afina.core.security.LoginResult
import dev.afina.core.security.PasswordPolicy
import dev.afina.core.security.PermissionManager
import dev.afina.core.skills.*
import dev.afina.core.speech.SpeechService
import dev.afina.core.speech.StreamingTts
import dev.afina.core.storage.CoreStore
import dev.afina.core.storage.SecureTokenStore
import dev.afina.core.agent.AgentRuntime
import dev.afina.core.web.WebService
import dev.afina.core.tools.*
import dev.afina.core.tools.VolumeTool
import dev.afina.core.integrations.*
import dev.afina.core.transport.ApiServer
import dev.afina.core.transport.DeviceHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.time.ZoneId

class AssistantRuntime(val context: Context) {
    private val appVersion = dev.afina.core.BuildConfig.VERSION_NAME.removeSuffix("-e2e")
    val version = "CORE-${appVersion.substringBefore('.').padStart(3, '0')}.${appVersion.substringAfter('.')}/$appVersion"
    /** Stable HTTP/WS contract version for portable clients. */
    val apiVersion = "1"
    val startedAt = System.currentTimeMillis()
    val store = CoreStore(context)
    val dashboard = dev.afina.core.dashboard.DashboardRepository(store)
    val settings = dev.afina.core.storage.SettingsRegistry(store)
    val metrics = MetricsRegistry()
    val traces = RequestTraceStore()
    val log = StructuredLog(context, metrics)
    val dialogLog = dev.afina.core.observability.DialogLog(
        context.getExternalFilesDir("logs") ?: java.io.File(context.filesDir, "logs"),
    )
    val events = EventBus(store, metrics)
    val auth = AuthService(store)
    val permissions = PermissionManager()
    val router = IntentRouter()
    val conversation = dev.afina.core.chat.ConversationService(store)
    val llm = LlmGateway(store, metrics, log)
    val speech = SpeechService(context, store, metrics)
    val liveConversation = dev.afina.core.speech.LiveConversationController()
    private val speechModels = dev.afina.core.setup.SpeechModels(context)
    val speechPreparation = speechModels.state
    val updates = dev.afina.core.setup.CoreUpdates(context)
    val wakeState = kotlinx.coroutines.flow.MutableStateFlow(dev.afina.core.wake.WakeStatus())

    /** Device-wide stage independent of any open screen. */
    val serverState = kotlinx.coroutines.flow.MutableStateFlow(ServerState(locked = true))
    private val accessLockedState = kotlinx.coroutines.flow.MutableStateFlow(true)
    val accessLocked: kotlinx.coroutines.flow.StateFlow<Boolean> = accessLockedState
    @Volatile private var accessLockedValue = true
    /** Registered by AssistantService to stop/start microphone capture. */
    @Volatile var accessLockChangedHandler: ((Boolean) -> Unit)? = null
    /** Random header value that distinguishes in-process LocalApi calls from remote clients. */
    val localApiSecret: String = java.util.UUID.randomUUID().toString()
    private val serverStateLock = Any()
    @Volatile var manualListenHandler: (() -> Boolean)? = null
    /** Registered by WakeController to cancel the local answer job on stop. */
    @Volatile var cancelAnswerHandler: (() -> Unit)? = null
    @Volatile var manualCaptureActive = false
    @Volatile var visibleActivity: java.lang.ref.WeakReference<android.app.Activity>? = null

    /**
     * Updates the visible stage and/or the last phrase/reply/tool. Level-only
     * updates stay local and are not broadcast over the admin WebSocket.
     */
    fun updateServerState(
        stage: ServerStage? = null,
        phrase: String? = null,
        reply: String? = null,
        tool: String? = null,
        error: String? = null,
        micLevel: Float? = null,
        ttsLevel: Float? = null,
        locked: Boolean? = null,
        broadcast: Boolean? = null,
        confirmationId: String? = null,
        confirmationPrompt: String? = null,
        clearConfirmation: Boolean = false,
        displayText: String? = null,
    ): ServerState {
        if (accessLockedValue && stage != null && stage != ServerStage.IDLE) {
            // A cancelled request must not paint an error or confirmation over
            // the locked dashboard.
            return serverState.value
        }
        val next = synchronized(serverStateLock) {
            val now = System.currentTimeMillis()
            var s = serverState.value
            if (stage != null && stage != s.stage) s = s.copy(stage = stage, since = now)
            if (phrase != null) s = s.copy(lastPhrase = phrase.take(2000))
            if (reply != null) s = s.copy(lastReply = reply.take(4000), displayText = displayText.orEmpty().take(8000))
            if (tool != null) s = s.copy(activeTool = tool.take(80))
            if (error != null) s = s.copy(errorCode = error.take(120))
            if (micLevel != null) s = s.copy(micLevel = micLevel.coerceIn(0f, 1f))
            if (ttsLevel != null) s = s.copy(ttsLevel = ttsLevel.coerceIn(0f, 1f))
            if (locked != null) s = s.copy(locked = locked)
            if (clearConfirmation) s = s.copy(confirmationId = "", confirmationPrompt = "")
            if (confirmationId != null) s = s.copy(confirmationId = confirmationId)
            if (confirmationPrompt != null) s = s.copy(confirmationPrompt = confirmationPrompt.take(8000))
            when (stage) {
                ServerStage.IDLE -> s = s.copy(activeTool = "", errorCode = "", micLevel = 0f, ttsLevel = 0f)
                ServerStage.WAKE, ServerStage.LISTENING -> s = s.copy(activeTool = "", errorCode = "")
                ServerStage.THINKING -> s = s.copy(
                    activeTool = "", errorCode = "", confirmationId = "", confirmationPrompt = "", displayText = "",
                )
                ServerStage.TOOL -> s = s.copy(errorCode = "")
                ServerStage.SPEAKING -> s = s.copy(activeTool = "", errorCode = "", micLevel = 0f)
                ServerStage.CONFIRM -> s = s.copy(activeTool = "", errorCode = "", micLevel = 0f)
                ServerStage.ERROR -> s = s.copy(activeTool = "", micLevel = 0f, ttsLevel = 0f)
                ServerStage.CANCELLED -> s = s.copy(activeTool = "", micLevel = 0f, ttsLevel = 0f)
                null -> Unit
            }
            serverState.value = s
            s
        }
        val shouldBroadcast = broadcast ?: (stage != null || phrase != null || reply != null || tool != null || error != null)
        if (stage != null) {
            events.publish("ServerStateChanged", mapOf("stage" to stage.name), persistent = false)
        }
        if (shouldBroadcast) {
            scope.launch { deviceHub?.broadcastServerState(next) }
        }
        return next
    }

    fun showResult(result: CoreResult, speaking: Boolean = false) {
        updateServerState(
            stage = when {
                result.status == CoreStatus.ERROR -> ServerStage.ERROR
                result.requiresConfirmation -> ServerStage.CONFIRM
                speaking -> ServerStage.SPEAKING
                else -> ServerStage.IDLE
            },
            reply = result.text.orEmpty(),
            displayText = result.displayText,
            error = result.error?.code,
            confirmationId = result.confirmationId,
            confirmationPrompt = result.confirmationPrompt,
            clearConfirmation = !result.requiresConfirmation,
        )
    }

    fun updateServerStageIf(from: ServerStage, to: ServerStage) {
        if (serverState.value.stage == from) updateServerState(stage = to)
    }

    fun requestManualListen(): Boolean = manualListenHandler?.invoke() ?: false

    @Volatile private var answerCancelled = false
    fun beginAnswer() { answerCancelled = false }
    fun isAnswerCancelled(): Boolean = answerCancelled

    /** Stops the current spoken answer and returns the scene to cancelled. */
    fun stopAnswer() {
        answerCancelled = true
        cancelAnswerHandler?.invoke()
        activeSpeechStreams.values.forEach { it.cancel(stopEngine = false) }
        activeSpeechStreams.clear()
        runCatching { speech.stopTts() }
        runCatching { dev.afina.core.ui.stopPlayback() }
        updateServerState(stage = ServerStage.CANCELLED)
        scope.launch {
            kotlinx.coroutines.delay(1_200)
            if (serverState.value.stage == ServerStage.CANCELLED) {
                updateServerState(stage = ServerStage.IDLE)
            }
        }
    }

    /** The dashboard lock disables command execution. */
    fun isEffectivelyLocked(): Boolean = accessLockedValue

    fun isAccessLocked(): Boolean = accessLockedValue

    /**
     * Locks command execution and stops the local microphone. The dashboard
     * clock and cached widgets stay visible; the server itself keeps running.
     */
    fun setAccessLocked(locked: Boolean, reason: String = "manual") {
        if (accessLockedValue == locked) return
        accessLockedValue = locked
        accessLockedState.value = locked
        if (locked) {
            val pending = activeRequests.toMap()
            activeRequests.clear()
            pending.forEach { (id, entry) ->
                entry.second.cancel(kotlinx.coroutines.CancellationException("access_locked"))
                clientToolHub.cancelRequest(id)
            }
            activeSpeechStreams.values.forEach { it.cancel(stopEngine = false) }
            activeSpeechStreams.clear()
            runCatching { speech.stopTts() }
            runCatching { dev.afina.core.ui.stopPlayback() }
            verifyConfirmationsCleared()
            serverState.value = serverState.value.copy(
                lastPhrase = "", lastReply = "", activeTool = "", errorCode = "",
                micLevel = 0f, ttsLevel = 0f,
            )
            updateServerState(
                stage = ServerStage.IDLE, phrase = "", reply = "", tool = "", error = "",
                micLevel = 0f, ttsLevel = 0f, locked = true, broadcast = true, clearConfirmation = true,
            )
            log.info("access_locked", mapOf("reason" to reason))
        } else {
            updateServerState(stage = ServerStage.IDLE, locked = false, broadcast = true)
            log.info("access_unlocked", mapOf("reason" to reason))
        }
        accessLockChangedHandler?.invoke(locked)
    }

    private fun verifyConfirmationsCleared() {
        runCatching { store.clearPendingConfirmations() }
    }
    private val displayWakeRequestFlow = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val displayWakeRequest: kotlinx.coroutines.flow.StateFlow<Long> = displayWakeRequestFlow
    fun requestDisplayWake() {
        displayWakeRequestFlow.value = displayWakeRequestFlow.value + 1
    }
    private val activeSpeechStreams = java.util.concurrent.ConcurrentHashMap<String, StreamingTts>()
    fun beginSpeechStream(ownerKey: String, tts: StreamingTts) {
        // Cancel only the previous stream of the same user/device. Another
        // user's independent answer must keep its own speech.
        activeSpeechStreams.put(ownerKey, tts)?.cancel(stopEngine = false)
    }
    fun endSpeechStream(ownerKey: String, tts: StreamingTts) {
        activeSpeechStreams.remove(ownerKey, tts)
    }
    fun cancelActiveSpeech(ownerKey: String) {
        activeSpeechStreams.remove(ownerKey)?.cancel(stopEngine = false)
        if (activeSpeechStreams.isEmpty()) speech.stopTts()
    }

    private val activeRequests = java.util.concurrent.ConcurrentHashMap<String, Pair<String, kotlinx.coroutines.Job>>()
    fun registerActiveRequest(requestId: String, ownerKey: String, job: kotlinx.coroutines.Job) {
        activeRequests[requestId] = ownerKey to job
    }

    fun unregisterActiveRequest(requestId: String) {
        activeRequests.remove(requestId)
    }

    /**
     * Explicit client cancellation. The HTTP stream may stay readable after the
     * client stops consuming it, so the server must stop the matching job by id
     * and verify that the caller owns it.
     */
    fun cancelRequest(requestId: String, ownerKey: String): Boolean {
        val entry = activeRequests[requestId] ?: return false
        if (entry.first != ownerKey) return false
        entry.second.cancel(kotlinx.coroutines.CancellationException("client_cancelled"))
        return true
    }
    val tokens = SecureTokenStore(context)
    val deviceActions = DeviceActions()
    val clientToolHub = dev.afina.core.transport.ClientToolHub()
    val replayGuard = dev.afina.core.security.ReplayGuard(store)
    val requestLimiter = dev.afina.core.security.TokenBucketRateLimiter(240.0, 4.0)
    val authLimiter = dev.afina.core.security.TokenBucketRateLimiter(20.0, 0.2)
    val registrationLimiter = dev.afina.core.security.TokenBucketRateLimiter(10.0, 0.1)
    val web = WebService(store, metrics)
    init {
        // Keep the existing local SearXNG profile as a fallback, but make the
        // keyless DuckDuckGo search the default so web tools survive the PC
        // being switched off.
        runCatching { web.ensureStandaloneDefault() }
    }
    val tools = ToolRegistry()
    /** Thin modular core: every tool call passes through this runtime. */
    val toolRuntime = ToolRuntime(store, permissions, accessLocked = { isEffectivelyLocked() })
    val oauth = OAuthService(store)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val integrations = IntegrationService(store, toolRuntime, oauth)
    private val moduleScheduler = dev.afina.core.integrations.CoreModuleScheduler(store)
    private val moduleDiaryBridge = object : dev.afina.core.integrations.ModuleDiaryBridge {
        override fun recordEvent(
            userId: String, title: String, content: String, sourceRef: String,
            kind: String, eventAt: Long, dedupKey: String,
        ): String? {
            if (isEffectivelyLocked()) return null
            val target = toolRuntime.modules().firstOrNull { m ->
                m.builtin is dev.afina.core.integrations.ModuleDiaryBridge &&
                    toolRuntime.isModuleEnabled(userId, m.manifest.id)
            } ?: return null
            return (target.builtin as dev.afina.core.integrations.ModuleDiaryBridge)
                .recordEvent(userId, title, content, sourceRef, kind, eventAt, dedupKey)
        }

        override fun retractSource(userId: String, sourceRef: String): Int {
            val target = toolRuntime.modules().firstOrNull { m ->
                m.builtin is dev.afina.core.integrations.ModuleDiaryBridge
            } ?: return 0
            return (target.builtin as dev.afina.core.integrations.ModuleDiaryBridge).retractSource(userId, sourceRef)
        }
    }
    private val moduleInitiativeBridge = object : dev.afina.core.integrations.ModuleInitiativeBridge {
        override fun queueInitiative(userId: String, topic: String, reason: String, sourceRef: String, priority: Int): String? {
            if (isEffectivelyLocked()) return null
            val target = toolRuntime.modules().firstOrNull { m ->
                m.builtin is dev.afina.core.integrations.ModuleInitiativeBridge &&
                    toolRuntime.isModuleEnabled(userId, m.manifest.id)
            } ?: return null
            return (target.builtin as dev.afina.core.integrations.ModuleInitiativeBridge)
                .queueInitiative(userId, topic, reason, sourceRef, priority)
        }

        override fun closeInitiativesBySource(userId: String, sourceRef: String): Int {
            val target = toolRuntime.modules().firstOrNull { m ->
                m.builtin is dev.afina.core.integrations.ModuleInitiativeBridge
            } ?: return 0
            return (target.builtin as dev.afina.core.integrations.ModuleInitiativeBridge).closeInitiativesBySource(userId, sourceRef)
        }
    }
    private val moduleObservationBridge = object : dev.afina.core.integrations.ModuleObservationBridge {
        override fun recentObservations(userId: String, purpose: String, limit: Int): List<String> {
            if (isEffectivelyLocked()) return emptyList()
            val target = toolRuntime.modules().firstOrNull { m ->
                m.builtin is dev.afina.core.integrations.ModuleObservationBridge &&
                    toolRuntime.isModuleEnabled(userId, m.manifest.id)
            } ?: return emptyList()
            return (target.builtin as dev.afina.core.integrations.ModuleObservationBridge)
                .recentObservations(userId, purpose, limit.coerceIn(1, 20))
        }
    }
    private val moduleProjectBridge = object : dev.afina.core.integrations.ModuleProjectBridge {
        override fun handoffProject(
            userId: String, handoffId: String, title: String, goal: String,
            constraints: List<String>, deadlineAt: Long?, budgetLimit: Int?, facts: Map<String, String>,
        ): String? {
            if (userId.isBlank() || handoffId.isBlank() || isEffectivelyLocked()) return null
            val target = toolRuntime.modules().firstOrNull { m ->
                m.builtin is dev.afina.core.integrations.ModuleProjectBridge &&
                    toolRuntime.isModuleEnabled(userId, m.manifest.id)
            } ?: return null
            return runCatching {
                (target.builtin as dev.afina.core.integrations.ModuleProjectBridge)
                    .handoffProject(userId, handoffId, title, goal, constraints, deadlineAt, budgetLimit, facts)
            }.getOrNull()
        }
    }
    private val moduleVisualBridge = object : dev.afina.core.integrations.ModuleVisualBridge {
        override fun visualFrame(
            userId: String, deviceId: String, speech: dev.afina.core.integrations.VisualSpeechState,
        ): dev.afina.core.integrations.VisualFrame? = resolvePresenceFrame(userId, deviceId, speech)
    }

    private fun resolvePresenceFrame(
        userId: String, deviceId: String, speech: dev.afina.core.integrations.VisualSpeechState,
    ): dev.afina.core.integrations.VisualFrame? {
        val localDevice = localDeviceId()
        val localMode = localDevice?.let { localPresenceMode(it) } ?: "hidden"
        // The bridge never trusts arbitrary userId/deviceId args: only the signed-in
        // owner on this local device is private; other local-screen ids get shared/guest.
        val access = dev.afina.core.integrations.resolveVisualFrameAccess(
            requestedUserId = userId,
            requestedDeviceId = deviceId,
            currentUserId = currentUser()?.userId,
            localDeviceId = localDevice,
            locked = isEffectivelyLocked(),
            localMode = localMode,
            moduleEnabled = true,
        ) ?: return null
        val target = toolRuntime.modules().firstOrNull { m ->
            (m.builtin is dev.afina.core.integrations.ModuleVisualBridgeContext ||
                m.builtin is dev.afina.core.integrations.ModuleVisualBridge) &&
                toolRuntime.isModuleEnabled(access.userId, m.manifest.id)
        } ?: return null
        val frame = runCatching {
            when (val provider = target.builtin) {
                is dev.afina.core.integrations.ModuleVisualBridgeContext -> provider.visualFrame(
                    dev.afina.core.integrations.VisualFrameRequest(
                        userId = access.userId,
                        deviceId = access.deviceId,
                        localDeviceId = access.localDeviceId,
                        trustedPrivate = access.trustedPrivate,
                        speech = speech,
                    ),
                )
                is dev.afina.core.integrations.ModuleVisualBridge ->
                    if (access.trustedPrivate) provider.visualFrame(access.userId, access.localDeviceId, speech) else null
                else -> null
            }
        }.getOrNull() ?: return null
        return if (access.trustedPrivate && localMode == "static") frame.copy(staticMode = true) else frame
    }
    private val moduleHost = ModuleHost(
        context, dev.afina.core.integrations.CoreModuleData(store),
        permissions, oauth, events, metrics, llm, scope,
        toolRuntime::isModuleEnabled,
        moduleScheduler,
        { isEffectivelyLocked() },
        moduleDiaryBridge,
        moduleInitiativeBridge,
        moduleObservationBridge,
    ).also {
        it.projectBridge = moduleProjectBridge
        it.visualBridge = moduleVisualBridge
        it.feedRouter = dev.afina.core.integrations.RuntimeFeeds(toolRuntime, ::isEffectivelyLocked)
    }
    val moduleInstaller = ModuleInstaller(
        store, toolRuntime, context.filesDir,
        officialKey = context.assets.open("public-key.txt").bufferedReader().use { it.readText().trim() },
        loadCode = ModuleCodeLoader(moduleHost)::load,
        serverVersion = { appVersion },
    )
    val registry = RegistryService(context, store, moduleInstaller, toolRuntime)
    val skills = SkillRegistry()

    val widgets by lazy { dev.afina.core.dashboard.WidgetService(this) }

    fun moduleStorage(moduleId: String, userId: String): dev.afina.core.integrations.ModuleStorage =
        moduleHost.storage(moduleId, userId)

    fun presenceFrame(
        userId: String, deviceId: String, speech: dev.afina.core.integrations.VisualSpeechState,
    ): dev.afina.core.integrations.VisualFrame? = moduleVisualBridge.visualFrame(userId, deviceId, speech)

    /** Local per-device visual visibility; does not affect voice or tools. */
    fun localPresenceMode(deviceId: String): String =
        store.getSetting("presence_local_mode:${deviceId.take(80)}")?.takeIf { it in setOf("active", "static", "hidden") } ?: "active"

    fun setLocalPresenceMode(deviceId: String, mode: String) {
        if (mode !in setOf("active", "static", "hidden")) return
        store.setSetting("presence_local_mode:${deviceId.take(80)}", mode)
    }

    fun memoryExtension(): MemoryExtension? = toolRuntime.module("memory")?.builtin as? MemoryExtension
    private fun memoryExtensionFor(userId: String): MemoryExtension? =
        if (toolRuntime.isModuleEnabled(userId, "memory")) memoryExtension() else null

    fun memoryView(userId: String): dev.afina.core.memory.MemoryView {
        val extension = if (userId.isBlank()) memoryExtension() else memoryExtensionFor(userId)
        return dev.afina.core.memory.MemoryView(extension)
    }

    init {
        tools.register(VolumeTool())
            .register(CalculatorTool())
            .register(DeviceStatusTool())
            .register(DeviceControlTool())
            .register(SkillDiscoveryTool())

        // First-party builtin modules. Behavior lives in the module; the core
        // only knows toolId -> module -> execute.
        toolRuntime.register(TimeModule())
        val androidTools = AndroidSystemTools(context) { visibleActivity?.get() }
        toolRuntime.register(DeviceModule(store, clientToolHub, ::localDeviceId, androidTools))
        moduleInstaller.loadInstalled()
        refreshToolAdapters()
        skills.register(CalculatorSkill())
            .register(VolumeSkill())
            .register(DiagnosticsSkill())
            .register(SmallTalkSkill())

        // Temporary on-device test bypass, active only while this marker file
        // exists. Remove together with the owner-recovery bypass after testing.
        if (java.io.File(context.getExternalFilesDir(null), "temp_no_access_lock").exists()) {
            runCatching { setAccessLocked(false, "temporary_test_bypass") }
        }
    }

    @Volatile private var apiServer: ApiServer? = null
    @Volatile var deviceHub: DeviceHub? = null
    @Volatile var boundAddress: String = "127.0.0.1"
    @Volatile var tlsFingerprint: String = ""

    val scheduler = TaskScheduler(store, events, metrics,
        diagnostics = { diagnostics() },
        moduleCallHandler = { call ->
            val user = store.getUser(call.userId)
            val module = toolRuntime.module(call.moduleId)
            when {
                user == null || user.status != "active" ->
                    dev.afina.core.integrations.ModuleCallOutcome(false, error = "user_unavailable")
                module == null -> dev.afina.core.integrations.ModuleCallOutcome(false, error = "module_missing")
                !toolRuntime.isModuleEnabled(call.userId, call.moduleId) ->
                    dev.afina.core.integrations.ModuleCallOutcome(false, error = "module_disabled")
                user.status != "active" -> dev.afina.core.integrations.ModuleCallOutcome(false, error = "user_unavailable")
                module.builtin !is dev.afina.core.integrations.ScheduledModule ->
                    dev.afina.core.integrations.ModuleCallOutcome(false, error = "module_not_schedulable")
                else -> (module.builtin as dev.afina.core.integrations.ScheduledModule)
                    .onScheduledCall(call.copy(accessLocked = isEffectivelyLocked()))
            }
        })

    val agentRuntime = AgentRuntime(llm, tools, toolRuntime, events, metrics,
        maxIterations = llm.currentConfig().maxAgentIterations,
        maxToolCalls = llm.currentConfig().maxAgentToolCalls,
        maxParallelTools = llm.currentConfig().maxParallelTools,
        maxToolResultChars = llm.currentConfig().maxToolResultChars)

    val orchestrator = RequestOrchestrator(
        store = store,
        router = router,
        skills = skills,
        tools = tools,
        permissions = permissions,
        conversation = conversation,
        memoryExtension = ::memoryExtensionFor,
        agentRuntime = agentRuntime,
        triggerEnabled = { userId, trigger ->
            val tool = toolRuntime.module(trigger.moduleId)?.manifest?.intents?.get(trigger.intent)
            tool != null && toolRuntime.isModuleEnabled(userId, trigger.moduleId) &&
                toolRuntime.isToolAllowed(userId, "${trigger.moduleId}:$tool")
        },
        web = web,
        llm = llm,
        events = events,
        metrics = metrics,
        log = log,
        dialogLog = dialogLog,
        deviceActions = deviceActions,
        scheduler = scheduler,
        diagnostics = { diagnostics() },
        synthesizer = { text -> speech.synthesize(text) },
        accessLocked = { isEffectivelyLocked() },
    )

    private var speechSetupJob: Job? = null
    private var updateJob: Job? = null
    private var moduleMigration: Job? = null
    private val audio = context.getSystemService(AudioManager::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    fun initializeLocalDevice() {
        val existingId = tokens.get("device_id")
        val existingToken = tokens.get("device_token")
        if (existingId != null && existingToken != null && auth.authenticate(existingToken) != null) {
            deviceActions.localDeviceId = existingId
            store.setDeviceName(existingId, "Fold 5 (phone, server)")
            installLocalVolumeHandler(existingId)
            return
        }
        val registration = auth.registerLocalDevice("Fold 5 (phone, server)")
        tokens.put("device_id", registration.deviceId)
        tokens.put("device_token", registration.token)
        store.setDeviceOwnerIfEmpty(registration.deviceId, "admin")
        deviceActions.localDeviceId = registration.deviceId
        installLocalVolumeHandler(registration.deviceId)
    }

    fun localDeviceId(): String? = tokens.get("device_id")
    fun localDeviceToken(): String? = tokens.get("device_token")
    fun localPrincipalForWake(): dev.afina.core.model.AuthenticatedPrincipal? {
        initializeLocalDevice()
        return localDeviceToken()?.let { auth.authenticate(it) }
    }
    fun userToken(): String? = tokens.get("user_token")
    fun storeUserToken(token: String) = tokens.put("user_token", token)
    fun clearUserToken() = tokens.remove("user_token")

    /** The signed-in owner, or null when the dashboard runs before login. */
    fun currentPrincipal(): dev.afina.core.model.AuthenticatedPrincipal? =
        userToken()?.let { auth.authenticate(it) }

    /**
     * Owner principal for in-process actions after a biometric unlock. The open
     * access lock is the owner's consent; no PIN user token is required.
     */
    fun localOwnerPrincipal(): dev.afina.core.model.AuthenticatedPrincipal? {
        val owner = currentUser() ?: adminUser() ?: return null
        val deviceId = localDeviceId() ?: return null
        return dev.afina.core.model.AuthenticatedPrincipal(
            deviceId = deviceId,
            userId = owner.userId,
            role = owner.role,
            authLevel = dev.afina.core.model.AuthLevel.USER,
            tokenKind = "local",
            tokenExpiresAt = Long.MAX_VALUE,
        )
    }

    fun currentUser(): dev.afina.core.model.UserAccount? =
        currentPrincipal()?.userId?.let { store.getUser(it) }

    // ---------------------------------------------------------- onboarding
    fun hasAnyUser(): Boolean = store.listUsers().isNotEmpty()
    fun hasAdmin(): Boolean = store.firstAdmin() != null
    fun adminUser(): UserAccount? = store.firstAdmin()

    private fun localPrincipal(): AuthenticatedPrincipal? {
        initializeLocalDevice()
        val token = tokens.get("device_token") ?: return null
        return auth.authenticate(token)
    }

    /**
     * Creates the very first owner. This method is deliberately local-only:
     * it is called from the server phone's own activity, never from a remote
     * HTTP route. If an admin already exists it refuses.
     */
    fun createFirstOwner(userId: String, displayName: String, password: String): LoginResult {
        require(!hasAdmin()) { "Администратор уже существует. Войдите или восстановите доступ." }
        require(userId.matches(Regex("[a-zA-Z0-9._-]{3,32}"))) { "Имя пользователя: 3–32 латинских символа, цифры, точка, дефис." }
        PasswordPolicy.validate(password)?.let { throw IllegalArgumentException(it) }
        val principal = localPrincipal() ?: throw IllegalStateException("Локальное устройство не зарегистрировано.")
        if (!store.createUser(userId, displayName.ifBlank { userId }, Role.ADMIN, password)) {
            throw IllegalStateException("Пользователь с таким именем уже существует.")
        }
        val login = auth.login(userId, password, principal)
            ?: throw IllegalStateException("Не удалось войти после создания владельца.")
        storeUserToken(login.token)
        tokens.put("session_id", login.sessionId)
        store.setSetting("onboarding_done", "1")
        File(context.filesDir, "dev_pins.txt").delete()
        log.info("first_owner_created", mapOf("userId" to userId), "onboarding")
        return login
    }

    /**
     * Resets the existing administrator's password after the activity has
     * obtained physical device confirmation. It never creates a second admin.
     */
    fun recoverAdminPassword(newPassword: String): LoginResult {
        val admin = store.firstAdmin() ?: throw IllegalStateException("Администратор не найден.")
        PasswordPolicy.validate(newPassword)?.let { throw IllegalArgumentException(it) }
        val principal = localPrincipal() ?: throw IllegalStateException("Локальное устройство не зарегистрировано.")
        if (!store.setUserPin(admin.userId, newPassword)) throw IllegalStateException("Не удалось обновить пароль.")
        val login = auth.login(admin.userId, newPassword, principal)
            ?: throw IllegalStateException("Не удалось войти после восстановления.")
        storeUserToken(login.token)
        tokens.put("session_id", login.sessionId)
        store.setSetting("onboarding_done", "1")
        File(context.filesDir, "dev_pins.txt").delete()
        log.info("owner_password_recovered", mapOf("userId" to admin.userId), "onboarding")
        return login
    }

    fun changePassword(currentPassword: String, newPassword: String): Boolean {
        val userId = storeUserTokenUserId() ?: throw IllegalStateException("Сначала войдите.")
        if (!store.verifyPin(userId, currentPassword)) throw IllegalArgumentException("Текущий пароль неверен.")
        PasswordPolicy.validate(newPassword)?.let { throw IllegalArgumentException(it) }
        return store.setUserPin(userId, newPassword)
    }

    private fun storeUserTokenUserId(): String? {
        val token = tokens.get("user_token") ?: return null
        return auth.authenticate(token)?.userId
    }

    private fun installLocalVolumeHandler(deviceId: String) {
        deviceActions.localHandler = handler@ { action ->
            try {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val next = when (action.type) {
                    "set_volume" -> {
                        val level = action.params["level"]?.toIntOrNull()?.coerceIn(0, 100) ?: cur * 100 / max
                        level * max / 100
                    }
                    "adjust_volume" -> {
                        val delta = action.params["delta"]?.toIntOrNull() ?: 0
                        cur + delta * max / 100
                    }
                    else -> return@handler false
                }.coerceIn(0, max)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                store.setSetting("volume:$deviceId", (next * 100 / max).toString())
                true
            } catch (_: Throwable) { false }
        }
        deviceActions.localQuery = { query ->
            if (query == "volume") {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                (cur * 100 / max).toString()
            } else null
        }
    }

    @Synchronized
    fun startBackground() {
        scheduler.start()
        moduleInstaller.setBackgroundActive(true)
        if (moduleMigration?.isActive != true) moduleMigration = scope.launch {
            for (id in store.listInstalledModules().filter { it.type == "host" }.map { it.moduleId }.distinct()) {
                val owner = store.listUsers().firstOrNull {
                    store.getSetting("catalog_installed:${it.userId}:$id") == "1"
                } ?: continue
                if (toolRuntime.module(id) == null && registry.installFromCatalog(owner.userId, id, preserveEnabled = true).installed) {
                    refreshToolAdapters()
                }
            }
        }
        prepareSpeech()
        if (updates.supported && updateJob?.isActive != true) updateJob = scope.launch { updates.watch() }
        llm.reload()
    }

    @Synchronized
    fun prepareSpeech() {
        if (speechSetupJob?.isActive == true ||
            speech.isReady() && speechPreparation.value == dev.afina.core.setup.SpeechPreparation.Ready
        ) return
        speechSetupJob = scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            speechModels.prepare {
                val status = speech.initialize(retry = true)
                speech.isReady() && status.streamingAsrLoaded && status.vadLoaded
            }
            val status = speech.status()
            metrics.gauge("speech.load_ms", (SystemClock.elapsedRealtime() - t0).toDouble())
            log.info("speech_initialized", mapOf(
                "asr" to status.asrLoaded, "tts" to status.ttsLoaded,
                "speaker" to status.speakerLoaded, "error" to status.error,
            ))
            if (status.ttsLoaded) {
                runCatching { speech.ttsGateway.prewarm() }
                    .onFailure { log.warn("tts_prewarm_failed", mapOf("error" to (it.message ?: it.javaClass.simpleName))) }
            }
        }
    }

    @Synchronized
    fun stopPreparation() {
        updateJob?.cancel()
        speechSetupJob?.cancel()
    }

    @Synchronized
    fun startServer(): Boolean {
        if (apiServer != null) return true
        val hub = DeviceHub(events, metrics)
        deviceHub = hub
        deviceActions.remoteSender = { deviceId, action -> hub.sendAndAwait(deviceId, action) }
        val server = ApiServer(this)
        return try {
            server.start()
            apiServer = server
            boundAddress = server.boundAddress
            tlsFingerprint = server.tlsFingerprint
            log.info("server_started", mapOf("bind" to boundAddress, "tls" to 8443, "http" to "127.0.0.1:8091"))
            true
        } catch (e: Throwable) {
            log.error("server_start_failed", e)
            false
        }
    }

    @Synchronized
    fun stopServer() {
        try { apiServer?.stop() } catch (_: Throwable) {}
        apiServer = null
        deviceHub = null
        deviceActions.remoteSender = null
    }

    fun isServerRunning(): Boolean = apiServer != null

    fun shutdown() {
        stopPreparation()
        moduleMigration?.cancel()
        stopServer()
        scheduler.stop()
        moduleInstaller.setBackgroundActive(false)
        speech.release()
        try { store.closeStore() } catch (_: Throwable) {}
    }

    @Synchronized
    fun refreshToolAdapters() {
        val modules = toolRuntime.modules()
        tools.replaceModuleTools(toolRuntime.toolAdapters())
        skills.replaceModuleSkills(modules.filter { it.manifest.intents.isNotEmpty() }.map { ModuleSkill(it, toolRuntime) })
        router.updateTriggers(modules.flatMap { module ->
            module.manifest.triggers.map {
                dev.afina.core.router.ModuleTrigger(module.manifest.id, it.intent, it.phrases, it.params, exact = it.match == "exact")
            }
        })
        ModuleRegistryHolder.update(modules.map { it.manifest })
    }

    /** Human tool label for the live scene; module titles come from manifests. */
    fun toolTitle(name: String): String =
        toolRuntime.titleFor(name) ?: when {
            name.contains("web", ignoreCase = true) || name.contains("search", ignoreCase = true) -> "Поиск"
            name.startsWith("calculator", ignoreCase = true) -> "Калькулятор"
            name.startsWith("device", ignoreCase = true) -> "Устройство"
            name.contains("volume", ignoreCase = true) -> "Громкость"
            name.contains("skill", ignoreCase = true) -> "Навыки"
            else -> name.take(40)
        }

    /** Metadata-only list used by diagnostics; never includes tool arguments. */
    fun availableToolNames(principal: AuthenticatedPrincipal): List<String> {
        val snapshot = llm.snapshot("agent", autoSelect = true) ?: return emptyList()
        if (!snapshot.supportsTools) return emptyList()
        val allowedModules = toolRuntime.available(principal, principal.userId, principal.deviceId)
            .mapTo(hashSetOf()) { it.id }
        return tools.list().filter { meta ->
            val adapter = tools.get(meta.id) as? IntegrationToolAdapter
            if (adapter != null && adapter.toolId !in allowedModules) return@filter false
            if (snapshot.mode == "economy" && meta.id.startsWith("web")) return@filter false
            val decision = permissions.check(
                principal, null, Operation.EXECUTE,
                ResourceRef("tool", deviceId = principal.deviceId, risk = meta.risk),
            )
            decision.allowed || decision.requiresConfirmation
        }.map { it.id }.sorted()
    }

    /**
     * Ends a trace with the provider that actually answered. The configured
     * default can differ from the fallback after a refusal, so the trace must
     * not infer it from the active profile.
     */
    fun finishTrace(
        requestId: String,
        route: String = "",
        status: String = "ok",
        error: String? = null,
        tokensIn: Int = 0,
        tokensOut: Int = 0,
        toolsCalled: List<String> = emptyList(),
        refusals: List<String> = emptyList(),
    ) {
        val usage = llm.usageFor(requestId)
        traces.finish(
            requestId,
            route = route,
            model = llm.modelFor(requestId).ifBlank { llm.activeProvider()?.model.orEmpty() },
            provider = llm.providerForTrace(requestId),
            attempts = llm.attemptsFor(requestId).map { it.traceLabel() },
            reasoning = llm.reasoningFor(requestId),
            tokensIn = tokensIn.takeIf { it > 0 } ?: usage.first,
            tokensOut = tokensOut.takeIf { it > 0 } ?: usage.second,
            toolsCalled = toolsCalled,
            refusals = refusals,
            status = status,
            error = error,
        )
    }

    fun diagnostics(): Map<String, Any?> {
        val am = context.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val dm = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempTenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val levelRaw = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scaleRaw = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryLevel = if (levelRaw >= 0 && scaleRaw > 0) levelRaw * 100 / scaleRaw else -1
        val sp = speech.status()
        val llmStats = store.llmStats()
        return linkedMapOf(
            "uptimeS" to (System.currentTimeMillis() - startedAt) / 1000,
            "processRamMb" to dm.totalPss / 1024,
            "ramUsedMb" to (mi.totalMem - mi.availMem) / (1024 * 1024),
            "ramTotalMb" to mi.totalMem / (1024 * 1024),
            "batteryTempC" to if (tempTenths > 0) tempTenths / 10.0 else -1,
            "batteryLevel" to batteryLevel,
            "thermalStatus" to thermalLabel(),
            "ttsLoaded" to sp.ttsLoaded,
            "ttsVoice" to sp.voice,
            "asrLoaded" to sp.asrLoaded,
            "speakerLoaded" to sp.speakerLoaded,
            "streamingAsrLoaded" to sp.streamingAsrLoaded,
            "speechError" to (sp.error ?: ""),
            "queueDepth" to scheduler.queueDepth(),
            "backgroundStopped" to scheduler.isStopped(),
            "devicesConnected" to (deviceHub?.connectionCount() ?: 0),
            "llmCalls30d" to (llmStats["calls30d"] ?: 0),
            "llmSpendToday" to (llmStats["spendToday"] ?: 0.0),
            "databaseMessages" to store.messageCount(),
            "schemaVersion" to store.schemaVersion(),
            "embeddingModel" to (memoryExtension()?.embeddingId ?: "unavailable"),
            "serverRunning" to isServerRunning(),
            "boundAddress" to boundAddress,
            "tlsFingerprint" to tlsFingerprint,
        )
    }

    suspend fun networkDiagnostics(deep: Boolean): Map<String, Any?> = withContext(Dispatchers.IO) {
        val out = linkedMapOf<String, Any?>()
        out.putAll(dev.afina.core.net.NetworkDiagnostics.snapshot(context))
        out["llmUsesSystemProxy"] = false
        out["searchUsesSystemProxy"] = false
        val llm = runCatching { llm.userStatus() }.getOrNull()
        out["llmConfigured"] = llm?.get("configured")?.jsonPrimitive?.contentOrNull ?: "false"
        out["llmState"] = llm?.get("state")?.jsonPrimitive?.contentOrNull.orEmpty()
        out["llmModel"] = llm?.get("model")?.jsonPrimitive?.contentOrNull.orEmpty()
        out["llmProvider"] = llm?.get("providerId")?.jsonPrimitive?.contentOrNull.orEmpty()
        out["llmReasoningMode"] = llm?.get("reasoningMode")?.jsonPrimitive?.contentOrNull.orEmpty()
        out["llmLastError"] = llm?.get("lastError")?.jsonPrimitive?.contentOrNull.orEmpty()
        val wc = runCatching { web.currentConfig() }.getOrNull()
        val default = wc?.defaultProviderId?.let { id -> wc.profiles.firstOrNull { it.id == id } }
        val fallback = wc?.fallbackProviderId?.let { id -> wc.profiles.firstOrNull { it.id == id } }
        out["searchDefault"] = default?.id.orEmpty()
        out["searchDefaultType"] = default?.type.orEmpty()
        out["searchFallback"] = fallback?.id.orEmpty()
        out["searchFallbackType"] = fallback?.type.orEmpty()
        out.putAll(runCatching { web.runtimeStatus() }.getOrDefault(emptyMap()))
        if (deep) out.putAll(dev.afina.core.net.NetworkDiagnostics.probe())
        out
    }

    private fun thermalLabel(): String {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val power = context.getSystemService(android.os.PowerManager::class.java)
                when (power.currentThermalStatus) {
                    0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
                    4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"; else -> "UNKNOWN"
                }
            } else "UNKNOWN"
        } catch (_: Throwable) { "UNKNOWN" }
    }

    fun evaluateRouting(split: String): RoutingEvalResponse {
        val lines = try {
            context.assets.open("routing_dataset.jsonl").bufferedReader(Charsets.UTF_8).readLines()
        } catch (_: Throwable) { emptyList() }
        return RoutingEvaluator.evaluate(router, lines, split)
    }

    fun zone(): ZoneId = try { ZoneId.systemDefault() } catch (_: Throwable) { ZoneId.of("Europe/Moscow") }

    fun logExport(): File = log.logFile()
    fun dialogLogFile(): File = dialogLog.logFile()

    /** Last log lines for the read-only server screen. Admin-only at the route. */
    fun recentLogs(limit: Int = 50, filter: String = ""): List<String> {
        val file = log.logFile()
        if (!file.isFile) return emptyList()
        return try {
            val lines = file.readLines(Charsets.UTF_8)
            val needle = filter.trim()
            lines.asSequence()
                .filter { needle.isBlank() || it.contains(needle, ignoreCase = true) }
                .toList()
                .takeLast(limit.coerceIn(1, 200))
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
