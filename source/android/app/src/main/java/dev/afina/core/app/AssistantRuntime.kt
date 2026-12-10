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
import dev.afina.core.memory.MemoryService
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
    val settings = dev.afina.core.storage.SettingsRegistry(store)
    val metrics = MetricsRegistry()
    val traces = RequestTraceStore()
    val log = StructuredLog(context, metrics)
    val events = EventBus(store, metrics)
    val auth = AuthService(store)
    val permissions = PermissionManager()
    val router = IntentRouter()
    val memory = MemoryService(store)
    val llm = LlmGateway(store, metrics)
    val memoryRepository = dev.afina.core.memory.MemoryRepository(context, store)
    val embeddingModel = dev.afina.core.memory.EmbeddingFactory.create(context, store)
    val memoryRetrieval = dev.afina.core.memory.MemoryRetrieval(memoryRepository, embeddingModel)
    val contextBuilder = dev.afina.core.memory.ContextBuilder(store, memoryRepository, memoryRetrieval, memory)
    val memoryManager = dev.afina.core.memory.MemoryManager(memoryRepository, events) { item ->
        scope.launch {
            try { memoryRetrieval.index(item) } catch (_: Throwable) {}
        }
    }
    val memoryExtractor = dev.afina.core.memory.LocalMemoryExtractor()
    val memoryBackup = dev.afina.core.memory.MemoryBackupService(store, memoryRepository)
    val llmMemoryExtractor = dev.afina.core.memory.LlmMemoryExtractor(llm, memoryRepository, store)
    val memoryExtraction = dev.afina.core.memory.MemoryExtractionService(
        store, memoryRepository, memoryRetrieval, memoryExtractor, llmMemoryExtractor, memoryManager, events, metrics,
    )
    val speech = SpeechService(context, store, metrics)
    private val speechModels = dev.afina.core.setup.SpeechModels(context)
    val speechPreparation = speechModels.state
    val updates = dev.afina.core.setup.CoreUpdates(context)
    val wakeState = kotlinx.coroutines.flow.MutableStateFlow(dev.afina.core.wake.WakeStatus())
    val pinPrompt = kotlinx.coroutines.flow.MutableStateFlow<dev.afina.core.wake.PinPrompt?>(null)

    /** Device-wide stage independent of any open screen. */
    val serverState = kotlinx.coroutines.flow.MutableStateFlow(ServerState())
    private val serverStateLock = Any()
    @Volatile var manualListenHandler: (() -> Boolean)? = null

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
        broadcast: Boolean? = null,
    ): ServerState {
        val next = synchronized(serverStateLock) {
            val now = System.currentTimeMillis()
            var s = serverState.value
            if (stage != null && stage != s.stage) s = s.copy(stage = stage, since = now)
            if (phrase != null) s = s.copy(lastPhrase = phrase.take(2000))
            if (reply != null) s = s.copy(lastReply = reply.take(4000))
            if (tool != null) s = s.copy(activeTool = tool.take(80))
            if (error != null) s = s.copy(errorCode = error.take(120))
            if (micLevel != null) s = s.copy(micLevel = micLevel.coerceIn(0f, 1f))
            if (ttsLevel != null) s = s.copy(ttsLevel = ttsLevel.coerceIn(0f, 1f))
            when (stage) {
                ServerStage.IDLE -> s = s.copy(activeTool = "", errorCode = "", micLevel = 0f, ttsLevel = 0f)
                ServerStage.WAKE, ServerStage.LISTENING -> s = s.copy(activeTool = "", errorCode = "")
                ServerStage.THINKING -> s = s.copy(activeTool = "", errorCode = "")
                ServerStage.TOOL -> s = s.copy(errorCode = "")
                ServerStage.SPEAKING -> s = s.copy(activeTool = "", errorCode = "", micLevel = 0f)
                ServerStage.CONFIRM -> s = s.copy(activeTool = "", errorCode = "", micLevel = 0f)
                ServerStage.ERROR -> s = s.copy(activeTool = "", micLevel = 0f, ttsLevel = 0f)
                ServerStage.CANCELLED -> s = s.copy(activeTool = "", micLevel = 0f, ttsLevel = 0f)
                null -> Unit
            }
            s
        }
        serverState.value = next
        val shouldBroadcast = broadcast ?: (stage != null || phrase != null || reply != null || tool != null || error != null)
        if (stage != null) {
            events.publish("ServerStateChanged", mapOf("stage" to stage.name), persistent = false)
        }
        if (shouldBroadcast) {
            scope.launch { deviceHub?.broadcastServerState(next) }
        }
        return next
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

    // ---------------------------------------------------------- quick timer
    val quickTimer = kotlinx.coroutines.flow.MutableStateFlow(QuickTimerState())
    private var quickTimerJob: kotlinx.coroutines.Job? = null

    private fun armQuickTimer(endsAt: Long) {
        quickTimerJob?.cancel()
        quickTimerJob = scope.launch {
            kotlinx.coroutines.delay((endsAt - System.currentTimeMillis()).coerceAtLeast(0L))
            synchronized(serverStateLock) {
                val s = quickTimer.value
                if (s.status == "running" && !s.paused) {
                    quickTimer.value = s.copy(status = "finished", remainingMs = 0, endsAt = 0)
                }
            }
            scope.launch {
                kotlinx.coroutines.delay(20_000)
                if (quickTimer.value.status == "finished") quickTimer.value = QuickTimerState()
            }
        }
    }

    fun startQuickTimer(seconds: Int, label: String = "Таймер") {
        val duration = seconds.coerceIn(1, 86_400) * 1000L
        val endsAt = System.currentTimeMillis() + duration
        quickTimer.value = QuickTimerState(
            id = java.util.UUID.randomUUID().toString(),
            label = label.ifBlank { "Таймер" }.take(60),
            durationMs = duration,
            endsAt = endsAt,
            remainingMs = duration,
            paused = false,
            status = "running",
        )
        armQuickTimer(endsAt)
    }

    fun pauseQuickTimer() {
        val s = quickTimer.value
        if (s.status != "running" || s.paused) return
        val remaining = (s.endsAt - System.currentTimeMillis()).coerceAtLeast(0L)
        quickTimerJob?.cancel()
        quickTimer.value = s.copy(paused = true, remainingMs = remaining, endsAt = 0)
    }

    fun resumeQuickTimer() {
        val s = quickTimer.value
        if (s.status != "running" || !s.paused) return
        val endsAt = System.currentTimeMillis() + s.remainingMs.coerceAtLeast(1L)
        quickTimer.value = s.copy(paused = false, endsAt = endsAt)
        armQuickTimer(endsAt)
    }

    fun addQuickTimerMinute() {
        val s = quickTimer.value
        if (s.status != "running") return
        if (s.paused) {
            quickTimer.value = s.copy(remainingMs = s.remainingMs + 60_000)
        } else {
            val endsAt = s.endsAt + 60_000
            quickTimer.value = s.copy(endsAt = endsAt)
            armQuickTimer(endsAt)
        }
    }

    fun cancelQuickTimer() {
        quickTimerJob?.cancel()
        quickTimerJob = null
        quickTimer.value = QuickTimerState()
    }
    @Volatile var pinSubmitHandler: ((String) -> Unit)? = null
    @Volatile var pinCancelHandler: (() -> Unit)? = null
    fun submitPin(pin: String) { pinSubmitHandler?.invoke(pin) }
    fun cancelPin() {
        pinCancelHandler?.invoke()
        pinPrompt.value = null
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
    val weather = WeatherSkill()
    /** Thin modular core: every tool call passes through this runtime. */
    val toolRuntime = ToolRuntime(store, permissions)
    val oauth = OAuthService(store)
    val integrations = IntegrationService(store, toolRuntime, oauth)
    val moduleInstaller = ModuleInstaller(store, toolRuntime, context.filesDir) {
        version.substringAfter('/')
    }
    val registry = RegistryService(store, moduleInstaller, toolRuntime)
    val skills = SkillRegistry()

    init {
        tools.register(VolumeTool())
            .register(CalculatorTool())
            .register(ShoppingListTool())
            .register(TaskScheduleTool())
            .register(DeviceStatusTool())
            .register(DeviceControlTool())
            .register(SkillDiscoveryTool())
            .register(WebSearchTool())
            .register(WebFetchTool())

        // First-party builtin modules. Behavior lives in the module; the core
        // only knows toolId -> module -> execute.
        toolRuntime.register(TimeModule())
        toolRuntime.register(WeatherModule(weather))
        toolRuntime.register(MemoryModule(store, memoryRepository, memoryManager, memoryRetrieval, permissions))
        toolRuntime.register(DeviceModule(store, clientToolHub))
        toolRuntime.register(EmailModule(oauth))
        moduleInstaller.loadInstalled()
        ModuleRegistryHolder.update(toolRuntime.modules().map { it.manifest })
        for (adapter in toolRuntime.toolAdapters()) tools.register(adapter)

        // Local intent routing still resolves a skill id; builtin module skills
        // delegate their work to ToolRuntime.
        skills.register(ModuleSkill(toolRuntime.module("time")!!, toolRuntime))
            .register(ModuleSkill(toolRuntime.module("weather")!!, toolRuntime))
            .register(ModuleSkill(toolRuntime.module("android-device")!!, toolRuntime))
            .register(CalculatorSkill())
            .register(ShoppingSkill())
            .register(ReminderSkill())
            .register(VolumeSkill())
            .register(DiagnosticsSkill())
            .register(SmallTalkSkill())
            .register(ModuleSkill(toolRuntime.module("memory")!!, toolRuntime))
    }

    @Volatile var notifier: ((String, String) -> Boolean)? = null
    @Volatile private var apiServer: ApiServer? = null
    @Volatile var deviceHub: DeviceHub? = null
    @Volatile var boundAddress: String = "127.0.0.1"
    @Volatile var tlsFingerprint: String = ""

    val scheduler = TaskScheduler(store, events, metrics,
        notifier = { title, body -> notifier?.invoke(title, body) ?: false },
        diagnostics = { diagnostics() })

    val agentRuntime = AgentRuntime(llm, tools, events, metrics,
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
        memory = memory,
        contextBuilder = contextBuilder,
        memoryExtraction = memoryExtraction,
        memoryRepository = memoryRepository,
        memoryManager = memoryManager,
        memoryRetrieval = memoryRetrieval,
        agentRuntime = agentRuntime,
        web = web,
        llm = llm,
        events = events,
        metrics = metrics,
        log = log,
        deviceActions = deviceActions,
        scheduler = scheduler,
        diagnostics = { diagnostics() },
        synthesizer = { text -> speech.synthesize(text) },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var speechSetupJob: Job? = null
    private var updateJob: Job? = null
    private val memoryWorker = dev.afina.core.memory.MemoryWorker(scope, memoryExtraction, metrics)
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
        memoryWorker.start()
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
        stopServer()
        scheduler.stop()
        memoryWorker.stop()
        speech.release()
        try { store.closeStore() } catch (_: Throwable) {}
    }

    /** Registers adapters for modules installed after startup. */
    fun refreshToolAdapters() {
        for (adapter in toolRuntime.toolAdapters()) {
            if (tools.get(adapter.metadata.id) == null) {
                runCatching { tools.register(adapter) }
            }
        }
        ModuleRegistryHolder.update(toolRuntime.modules().map { it.manifest })
    }

    /** Metadata-only list used by diagnostics; never includes tool arguments. */
    fun availableToolNames(principal: AuthenticatedPrincipal): List<String> {
        val snapshot = llm.snapshot("agent") ?: return emptyList()
        if (!snapshot.supportsTools) return emptyList()
        val allowedModules = toolRuntime.available(principal, principal.userId, principal.deviceId)
            .map { it.functionName }
            .toSet()
        val moduleTools = toolRuntime.descriptors().map { it.functionName }.toSet()
        return tools.list().filter { meta ->
            if (meta.id in moduleTools) return@filter meta.id in allowedModules
            if (snapshot.mode == "economy" && meta.id.startsWith("web")) return@filter false
            if (meta.id.startsWith("memory") && principal.userId == null) return@filter false
            if (principal.userId == null && meta.id in setOf("shopping_list", "task_schedule")) return@filter false
            val decision = permissions.check(
                principal, null, Operation.EXECUTE,
                ResourceRef("tool", deviceId = principal.deviceId, risk = meta.risk),
            )
            decision.allowed || decision.requiresConfirmation
        }.map { it.id }.sorted()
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
            "embeddingModel" to embeddingModel.id,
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
