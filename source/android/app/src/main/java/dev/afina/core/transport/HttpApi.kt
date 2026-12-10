package dev.afina.core.transport

import dev.afina.core.app.AssistantRuntime
import dev.afina.core.memory.*
import dev.afina.core.model.*
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.security.ReplayGuard
import dev.afina.core.storage.CoreStore
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.utils.io.readAvailable
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.io.IOException
import java.time.Duration
import java.util.Base64
import java.util.UUID
import kotlin.math.roundToInt

class ApiException(val status: HttpStatusCode, val code: String, message: String) : RuntimeException(message)

private val appJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

class ApiServer(private val runtime: AssistantRuntime) {
    private var engine: ApplicationEngine? = null
    private var proxy: dev.afina.core.TlsProxy? = null

    @Volatile var boundAddress: String = "127.0.0.1"
        private set
    @Volatile var tlsFingerprint: String = ""
        private set

    fun start() {
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 8091) {
            apiModule(runtime)
        }.start(wait = false)
        try {
            val p = dev.afina.core.TlsProxy(runtime.context, listenPort = 8443, upstreamPort = 8091).apply { start() }
            engine = server
            proxy = p
            boundAddress = p.boundAddress
            tlsFingerprint = p.certificateFingerprint()
        } catch (e: Throwable) {
            try { server.stop(500, 1000) } catch (_: Throwable) {}
            throw e
        }
    }

    fun stop() {
        try { proxy?.stop() } catch (_: Throwable) {}
        try { engine?.stop(1000, 3000) } catch (_: Throwable) {}
        proxy = null
        engine = null
    }
}

fun Application.apiModule(runtime: AssistantRuntime) {
    install(ContentNegotiation) { json(appJson) }
    install(WebSockets) {
        pingPeriod = Duration.ofSeconds(15)
        timeout = Duration.ofSeconds(45)
        maxFrameSize = 256 * 1024
        masking = false
    }
    install(StatusPages) {
        exception<ApiException> { call, cause ->
            call.respond(cause.status, ApiErrorBody(CoreError(cause.code, cause.message ?: cause.code)))
        }
        exception<CancellationException> { _, cause -> throw cause }
        exception<Throwable> { call, cause ->
            runtime.log.error("http_error", cause, mapOf("path" to call.request.local.uri))
            call.respond(HttpStatusCode.InternalServerError, ApiErrorBody(CoreError("internal", "internal server error")))
        }
    }

    routing {
        get("/health") {
            call.respond(HealthResponse(
                status = "ok", version = runtime.version,
                uptimeS = (System.currentTimeMillis() - runtime.startedAt) / 1000,
                speechReady = runtime.speech.isReady(),
                database = runtime.store.integrityCheck(),
                tlsPort = 8443, httpLoopbackPort = 8091,
                apiVersion = runtime.apiVersion,
                serverId = runtime.tlsFingerprint,
            ))
        }

        route("/v1") {
            intercept(ApplicationCallPipeline.Plugins) {
                val path = call.request.path().trimEnd('/')
                val memoryPath = path == "/v1/memory" || path.startsWith("/v1/memory/") ||
                    path in setOf("/v1/profile", "/v1/projects", "/v1/admin/memory/reindex")
                val coreDataPath = path in setOf("/v1/memory/history", "/v1/memory/export", "/v1/memory/import")
                if (memoryPath && !coreDataPath) {
                    val principal = call.requirePrincipal(runtime) ?: return@intercept finish()
                    if (principal.userId == null || !runtime.toolRuntime.isModuleEnabled(principal.userId, "memory")) {
                        throw ApiException(HttpStatusCode.Conflict, "module_required",
                            "Установите и включите модуль «Память» в каталоге.")
                    }
                }
            }
            post("/devices/register") {
                if (!runtime.registrationLimiter.allow("register")) throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many attempts")
                val body = call.receiveLimitedJson<RegisterDeviceRequest>(64 * 1024)
                val reg = runtime.auth.registerDevice(body.name, body.bootstrapCode)
                    ?: throw ApiException(HttpStatusCode.Forbidden, "bad_bootstrap_code", "invalid pairing code")
                runtime.events.publish("DeviceConnected", mapOf("deviceId" to reg.deviceId, "name" to body.name), persistent = true)
                call.respond(RegisterDeviceResponse(reg.deviceId, reg.token, reg.expiresAt))
            }

            /**
             * Client capability report from the Companion app. Stored on the
             * device row so the tool runtime only offers device tools that the
             * connected client actually implements.
             */
            post("/client/capabilities") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val body = call.receiveLimitedJson<ClientCapabilitiesRequest>(32 * 1024)
                val capabilities = buildJsonObject {
                    put("appVersion", body.appVersion.take(32))
                    put("appVersionCode", body.appVersionCode)
                    put("android", body.android)
                    put("permissions", buildJsonObject {
                        for ((key, value) in body.permissions) put(key.take(32), value)
                    })
                    put("deviceTools", buildJsonArray {
                        body.deviceTools.distinct().take(32).forEach { add(JsonPrimitive(it.take(48))) }
                    })
                    put("screen", buildJsonObject {
                        for ((key, value) in body.screen) put(key.take(16), value)
                    })
                    put("reportedAt", System.currentTimeMillis())
                }.toString()
                runtime.store.updateDeviceRuntime(p.deviceId, body.appVersion, capabilities)
                runtime.events.publish(
                    "ClientCapabilities",
                    mapOf(
                        "deviceId" to p.deviceId,
                        "appVersion" to body.appVersion,
                        "tools" to body.deviceTools.size.toString(),
                    ),
                    persistent = false,
                )
                call.respond(ClientCapabilitiesResponse(true, p.deviceId, runtime.version))
            }

            /** Result of a device tool call that was sent over /v1/query/stream. */
            post("/client-tool/result") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val body = call.receiveLimitedJson<ClientToolResultRequest>(64 * 1024)
                if (body.callId.isBlank()) {
                    throw ApiException(HttpStatusCode.BadRequest, "call_id_required", "callId is required")
                }
                val payload = buildJsonObject {
                    put("ok", body.ok)
                    if (body.result != null) put("result", body.result)
                    if (!body.error.isNullOrBlank()) put("error", body.error.take(300))
                }
                val accepted = runtime.clientToolHub.complete(body.callId, p.deviceId, payload)
                call.respond(ClientToolResultResponse(accepted, duplicate = !accepted))
            }

            post("/auth/login") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.authLimiter.allow("login:${p.deviceId}")) throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many login attempts")
                if (p.authLevel != AuthLevel.DEVICE) throw ApiException(HttpStatusCode.BadRequest, "device_token_required", "login requires a device token")
                val body = call.receiveLimitedJson<LoginRequest>(16 * 1024)
                val result = runtime.auth.login(body.userId, body.pin, p)
                    ?: run {
                        runtime.events.publish("AuthFailed", mapOf("userId" to body.userId), persistent = true)
                        throw ApiException(HttpStatusCode.Unauthorized, "bad_credentials", "invalid credentials or temporarily locked")
                    }
                runtime.events.publish("UserIdentified", mapOf("userId" to result.userId, "deviceId" to p.deviceId), persistent = true)
                call.respond(LoginResponse(result.sessionId, result.token, result.expiresAt, result.userId, result.role, result.authLevel))
            }

            post("/auth/stepup") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.authLimiter.allow("stepup:${p.deviceId}")) throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many attempts")
                val body = call.receiveLimitedJson<StepUpRequest>(16 * 1024)
                val token = runtime.auth.stepUp(p, body.pin)
                    ?: throw ApiException(HttpStatusCode.Unauthorized, "bad_credentials", "invalid credentials")
                call.respond(StepUpResponse(token, System.currentTimeMillis() + 5 * 60 * 1000, AuthLevel.STRONG))
            }

            post("/auth/refresh") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val raw = call.bearerToken() ?: throw ApiException(HttpStatusCode.Unauthorized, "unauthorized", "missing token")
                val token = runtime.auth.rotate(p, raw)
                    ?: throw ApiException(HttpStatusCode.Unauthorized, "invalid_token", "cannot rotate token")
                call.respond(RefreshResponse(token))
            }

            post("/auth/logout") {
                val p = call.requirePrincipal(runtime) ?: return@post
                call.bearerToken()?.let { runtime.auth.logout(it) }
                call.respond(toJson(mapOf("ok" to true)))
            }

            post("/query") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.requestLimiter.allow("req:${p.deviceId}")) throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many requests")
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<QueryRequest>(32 * 1024)
                if (body.text.isBlank()) throw ApiException(HttpStatusCode.BadRequest, "empty_text", "text is required")
                if (body.text.length > 4000) throw ApiException(HttpStatusCode.BadRequest, "text_too_long", "max 4000 characters")
                val headerRequestId = call.request.headers["X-Request-Id"]!!
                if (body.requestId != null && body.requestId != headerRequestId) {
                    throw ApiException(HttpStatusCode.BadRequest, "request_id_mismatch", "body requestId differs from X-Request-Id")
                }
                val speechOwner = p.userId ?: p.deviceId
                runtime.cancelActiveSpeech(speechOwner)
                val status = if (p.authLevel in setOf(AuthLevel.USER, AuthLevel.STRONG)) IdentityStatus.RECOGNIZED else IdentityStatus.UNKNOWN
                val sessionId = call.sessionFor(runtime, p, body.sessionId, status, p.authLevel, p.userId, create = true)!!
                runtime.traces.begin(
                    headerRequestId, p.userId, p.deviceId, sessionId,
                    runtime.availableToolNames(p), runtime.llm.activeProvider()?.model.orEmpty(),
                    origin = "http",
                )
                runtime.traces.stage(headerRequestId, "route")
                runtime.updateServerState(stage = ServerStage.THINKING, phrase = body.text.trim())
                val request = CoreRequest(
                    requestId = headerRequestId,
                    correlationId = headerRequestId,
                    sessionId = sessionId,
                    deviceId = p.deviceId,
                    principal = p,
                    speakerIdentity = null,
                    authenticationLevel = p.authLevel,
                    effectiveUserId = p.userId,
                    inputType = InputType.TEXT,
                    content = body.text.trim(),
                    timestamp = System.currentTimeMillis(),
                    locale = body.locale ?: "ru-RU",
                    timezone = body.timezone ?: runtime.zone().id,
                    origin = "http",
                    capabilities = emptySet(),
                    executionDeadline = System.currentTimeMillis() + 30_000,
                )
                val result = try {
                    runtime.orchestrator.handle(
                        request, wantAudio = body.wantAudio,
                        onTool = { name -> runtime.updateServerState(stage = ServerStage.TOOL, tool = name) },
                        onToolDone = { _, _ -> runtime.updateServerState(stage = ServerStage.THINKING) },
                    )
                } catch (e: Throwable) {
                    runtime.updateServerState(stage = ServerStage.ERROR, error = e.message?.take(120) ?: "error")
                    runtime.traces.finish(
                        headerRequestId, status = "error", error = e.message?.take(160),
                        model = runtime.llm.activeProvider()?.model.orEmpty(),
                        reasoning = runtime.llm.reasoningFor(headerRequestId),
                    )
                    throw e
                }
                val usage = runtime.llm.usageFor(headerRequestId)
                runtime.traces.finish(
                    headerRequestId,
                    route = result.route.orEmpty(),
                    model = runtime.llm.activeProvider()?.model.orEmpty(),
                    reasoning = runtime.llm.reasoningFor(headerRequestId),
                    toolsCalled = result.executedActions.mapNotNull { it.type },
                    refusals = listOfNotNull(result.error?.code),
                    tokensIn = usage.first, tokensOut = usage.second,
                    status = result.status.name.lowercase(),
                    error = result.error?.code,
                )
                runtime.updateServerState(
                    stage = if (result.requiresConfirmation) ServerStage.CONFIRM else ServerStage.IDLE,
                    reply = result.text.orEmpty(),
                    error = result.error?.code,
                )
                call.respond(result)
            }

            post("/query/stream") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.requestLimiter.allow("req:${p.deviceId}")) throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many requests")
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<QueryRequest>(32 * 1024)
                if (body.text.isBlank()) throw ApiException(HttpStatusCode.BadRequest, "empty_text", "text is required")
                if (body.text.length > 4000) throw ApiException(HttpStatusCode.BadRequest, "text_too_long", "max 4000 characters")
                val headerRequestId = call.request.headers["X-Request-Id"]!!
                if (body.requestId != null && body.requestId != headerRequestId) {
                    throw ApiException(HttpStatusCode.BadRequest, "request_id_mismatch", "body requestId differs from X-Request-Id")
                }
                // A new answer supersedes any speech still being produced for
                // the previous answer, even when the old HTTP stream is open.
                val speechOwner = p.userId ?: p.deviceId
                runtime.cancelActiveSpeech(speechOwner)
                val status = if (p.authLevel in setOf(AuthLevel.USER, AuthLevel.STRONG)) IdentityStatus.RECOGNIZED else IdentityStatus.UNKNOWN
                val sessionId = call.sessionFor(runtime, p, body.sessionId, status, p.authLevel, p.userId, create = true)!!
                runtime.traces.begin(
                    headerRequestId, p.userId, p.deviceId, sessionId,
                    runtime.availableToolNames(p), runtime.llm.activeProvider()?.model.orEmpty(),
                    origin = "http_stream",
                )
                runtime.traces.stage(headerRequestId, "route")
                val request = CoreRequest(
                    requestId = headerRequestId,
                    correlationId = headerRequestId,
                    sessionId = sessionId,
                    deviceId = p.deviceId,
                    principal = p,
                    speakerIdentity = null,
                    authenticationLevel = p.authLevel,
                    effectiveUserId = p.userId,
                    inputType = InputType.TEXT,
                    content = body.text.trim(),
                    timestamp = System.currentTimeMillis(),
                    locale = body.locale ?: "ru-RU",
                    timezone = body.timezone ?: runtime.zone().id,
                    origin = "http_stream",
                    capabilities = emptySet(),
                    executionDeadline = System.currentTimeMillis() + 60_000,
                )
                val streamJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                call.respondTextWriter(ContentType.parse("application/x-ndjson")) {
                    if (streamJob != null) runtime.registerActiveRequest(headerRequestId, speechOwner, streamJob)
                    runtime.clientToolHub.streamStarted(p.deviceId)
                    val writer = this
                    val startedAt = System.nanoTime()
                    var sequence = 0
                    var tts: dev.afina.core.speech.StreamingTts? = null
                    var inTool = false
                    var generating = false
                    var speaking = false
                    var audioErrorSent = false
                    var channelClosed = false
                    val streamed = StringBuilder()
                    fun emit(type: String, extra: Map<String, Any?> = emptyMap()) {
                        if (channelClosed) return
                        synchronized(writer) {
                            if (channelClosed) return
                            val obj = buildJsonObject {
                                put("type", type)
                                put("requestId", headerRequestId)
                                put("seq", sequence++)
                                put("ts", System.currentTimeMillis())
                                for ((k, v) in extra) {
                                    when (v) {
                                        null -> JsonNull
                                        is Boolean -> put(k, v)
                                        is Number -> put(k, v.toDouble())
                                        is JsonPrimitive -> put(k, v)
                                        is JsonElement -> put(k, v)
                                        else -> put(k, v.toString())
                                    }
                                }
                            }
                            try {
                                writer.write(obj.toString())
                                writer.write("\n")
                                writer.flush()
                            } catch (e: IOException) {
                                // The client cancelled or dropped the connection. The
                                // stream is over; never let a late TTS callback crash
                                // the whole server process with a broken pipe.
                                channelClosed = true
                            }
                        }
                    }
                    fun emitAudioError(message: String) {
                        if (audioErrorSent) return
                        audioErrorSent = true
                        emit("audio_error", mapOf("error" to message.take(160)))
                    }
                    var lastState = ""
                    fun emitState(state: String, label: String) {
                        if (state == lastState) return
                        lastState = state
                        emit("state", mapOf("state" to state, "label" to label))
                    }
                    fun ensureTts(): dev.afina.core.speech.StreamingTts? {
                        if (!body.wantAudio || inTool) return null
                        if (!runtime.speech.status().ttsLoaded) {
                            emitAudioError("TTS engine is not loaded")
                            return null
                        }
                        return tts ?: dev.afina.core.speech.StreamingTts(
                            runtime.speech, runtime.metrics,
                            onAudio = { wav, sentence ->
                            val rate = runCatching { dev.afina.core.WavReader.read(wav).sampleRate }
                                .getOrDefault(48_000)
                            emit("audio_chunk", mapOf(
                                "audioWavBase64" to Base64.getEncoder().encodeToString(wav),
                                "sentence" to sentence,
                                "sampleRate" to rate,
                            ))
                            if (!speaking) {
                                speaking = true
                                runtime.traces.stage(headerRequestId, "speaking")
                                runtime.updateServerState(stage = ServerStage.SPEAKING)
                                emitState("SPEAKING", "Озвучиваю ответ")
                                emit("stage", mapOf("name" to "speaking", "label" to "Озвучиваю ответ"))
                            }
                            },
                            onError = { message -> emitAudioError(message) },
                        ).also {
                            tts = it
                            runtime.beginSpeechStream(speechOwner, it)
                        }
                    }
                    try {
                        runtime.updateServerState(stage = ServerStage.THINKING, phrase = body.text)
                        emit("request_started", mapOf("text" to body.text, "userId" to p.userId, "auth" to p.authLevel.name))
                        emit("stage", mapOf("name" to "accepted", "label" to "Запрос принят"))
                        emitState("PROCESSING", "Готовлю ответ")
                        emit("speech_recognized", mapOf("text" to body.text))
                        emit("identity_resolved", mapOf("status" to status.name, "userId" to p.userId))
                        emit("thinking_started")
                        emit("stage", mapOf("name" to "analysis", "label" to "Анализирую запрос"))
                        emitState("LLM_REQUEST_STARTED", "Запрос к модели")
                        val result = runtime.orchestrator.handle(request, wantAudio = false,
                            onDelta = { piece ->                                ensureTts()?.feed(piece)
                                streamed.append(piece)
                                if (!generating) {
                                    generating = true
                                    runtime.traces.stage(headerRequestId, "generating")
                                    emitState("GENERATING_RESPONSE", "Генерирую ответ")
                                    emit("stage", mapOf("name" to "generating", "label" to "Формирую ответ"))
                                }
                                emit("text_delta", mapOf("text" to piece))
                            },
                            onReasoning = { piece ->
                                if (piece.isNotBlank() && !generating) {
                                    emitState("REASONING", "Обдумываю ответ")
                                }
                            },
                            onTool = { name ->
                                inTool = true
                                try { tts?.cancel() } catch (_: Throwable) {}
                                tts = null
                                runtime.traces.tool(headerRequestId, name)
                                val label = toolLabel(name)
                                val search = name.contains("web", true) || label.contains("поиск", true)
                                runtime.updateServerState(stage = ServerStage.TOOL, tool = label)
                                emitState(if (search) "SEARCHING" else "EXECUTING_TOOL", label)
                                emit("tool_started", mapOf("tool" to name, "label" to label))
                                emit("stage", mapOf("name" to "tool", "label" to "Инструмент: $label", "tool" to name))
                            },
                            onToolDone = { name, ok ->
                                inTool = false
                                runtime.traces.stage(headerRequestId, "tool_done", name)
                                runtime.updateServerState(stage = ServerStage.THINKING)
                                emit("tool_completed", mapOf("tool" to name, "success" to ok))
                                emitState("PROCESSING", "Обрабатываю результат")
                                emit("stage", mapOf("name" to "processing", "label" to "Обрабатываю результат"))
                            },
                            onClientTool = { deviceId, tool, args, timeoutMs ->
                                runtime.clientToolHub.call(deviceId, headerRequestId, tool, args, timeoutMs) { event ->
                                    emit("client_tool_call", mapOf(
                                        "callId" to event["callId"],
                                        "tool" to event["tool"],
                                        "args" to event["args"],
                                        "timeoutMs" to event["timeoutMs"],
                                    ))
                                }
                            },
                        )
                        if (streamed.isEmpty() && !result.text.isNullOrBlank()) {
                            // A failed turn still shows its friendly error text, but
                            // it must never be synthesized as a spoken answer.
                            if (result.status != CoreStatus.ERROR) ensureTts()?.feed(result.text!!)
                            emit("text_delta", mapOf("text" to result.text))
                        }
                        if (result.status == CoreStatus.ERROR) tts?.cancel() else tts?.finish()
                        if (result.requiresConfirmation) {
                            runtime.traces.stage(headerRequestId, "confirmation")
                            runtime.updateServerState(stage = ServerStage.CONFIRM, reply = result.text.orEmpty())
                            emit("stage", mapOf("name" to "confirmation", "label" to "Ожидаю подтверждения"))
                            emit("confirmation_required", mapOf(
                                "confirmationId" to result.confirmationId,
                                "prompt" to result.text,
                            ))
                        }
                        val usage = runtime.llm.usageFor(headerRequestId)
                        val reasoning = runtime.llm.reasoningFor(headerRequestId)
                        runtime.traces.finish(
                            headerRequestId,
                            route = result.route.orEmpty(),
                            model = runtime.llm.activeProvider()?.model.orEmpty(),
                            reasoning = reasoning,
                            tokensIn = usage.first, tokensOut = usage.second,
                            status = result.status.name.lowercase(),
                            error = result.error?.code,
                        )
                        runtime.updateServerState(
                            stage = when {
                                result.status == CoreStatus.ERROR -> ServerStage.ERROR
                                result.requiresConfirmation -> ServerStage.CONFIRM
                                else -> ServerStage.IDLE
                            },
                            reply = result.text.orEmpty(),
                            error = result.error?.code,
                        )
                        emit("stage", mapOf("name" to if (result.status == CoreStatus.ERROR) "error" else "done", "label" to if (result.status == CoreStatus.ERROR) "Ошибка" else "Готово"))
                        emitState(if (result.status == CoreStatus.ERROR) "ERROR" else "COMPLETED", if (result.status == CoreStatus.ERROR) "Ошибка" else "Готово")
                        emit("trace", mapOf(
                            "route" to result.route,
                            "model" to runtime.llm.activeProvider()?.model,
                            "reasoning" to reasoning,
                            "conversationId" to sessionId,
                            "toolsAllowed" to buildJsonArray {
                                runtime.availableToolNames(p).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                            },
                            "tokensIn" to usage.first,
                            "tokensOut" to usage.second,
                        ))
                        emit("response_completed", mapOf(
                            "text" to result.text,
                            "status" to result.status.name,
                            "route" to result.route,
                            "confirmationId" to result.confirmationId,
                            "sessionId" to result.sessionId,
                            "metrics" to buildJsonObject {
                                put("wallMs", (System.nanoTime() - startedAt) / 1e6)
                                for ((k, v) in result.metrics) put(k, v)
                            },
                        ))
                    } catch (e: CancellationException) {
                        runtime.traces.finish(
                            headerRequestId, status = "cancelled", error = "cancelled",
                            model = runtime.llm.activeProvider()?.model.orEmpty(),
                            reasoning = runtime.llm.reasoningFor(headerRequestId),
                        )
                        try { tts?.cancel() } catch (_: Throwable) {}
                        runtime.updateServerState(stage = ServerStage.CANCELLED)
                        runCatching { emitState("CANCELLED", "Остановлено") }
                        throw e
                    } catch (e: Throwable) {
                        runtime.traces.refusal(headerRequestId, e.javaClass.simpleName)
                        runtime.traces.finish(
                            headerRequestId, status = "error", error = e.message?.take(160),
                            model = runtime.llm.activeProvider()?.model.orEmpty(),
                            reasoning = runtime.llm.reasoningFor(headerRequestId),
                        )
                        try { tts?.cancel() } catch (_: Throwable) {}
                        runtime.updateServerState(stage = ServerStage.ERROR, error = e.message?.take(120) ?: "error")
                        runCatching { emitState("ERROR", "Ошибка") }
                        try { emit("request_failed", mapOf("error" to (e.message ?: e.javaClass.simpleName).take(300))) } catch (_: Throwable) {}
                    } finally {
                        runtime.unregisterActiveRequest(headerRequestId)
                        runtime.clientToolHub.cancelRequest(headerRequestId)
                        runtime.clientToolHub.streamStopped(p.deviceId)
                        tts?.let { runtime.endSpeechStream(speechOwner, it) }
                    }
                }
            }

            post("/cancel") {
                val p = call.requirePrincipal(runtime) ?: return@post
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<CancelRequest>(4 * 1024)
                val owner = p.userId ?: p.deviceId
                val cancelled = runtime.cancelRequest(body.requestId, owner)
                runtime.clientToolHub.cancelRequest(body.requestId)
                runtime.cancelActiveSpeech(owner)
                call.respond(toJson(mapOf("cancelled" to cancelled)))
            }

            post("/voice/transcribe") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.requestLimiter.allow("voice:${p.deviceId}")) {
                    throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many requests")
                }
                call.requireReplay(runtime, p)
                runtime.cancelActiveSpeech(p.userId ?: p.deviceId)
                if (!runtime.speech.isReady()) {
                    throw ApiException(HttpStatusCode.ServiceUnavailable, "speech_unavailable", "speech models are not loaded")
                }
                val bytes = call.receiveBytesLimited(15 * 1024 * 1024)
                if (bytes.size < 1000) throw ApiException(HttpStatusCode.BadRequest, "audio_too_short", "WAV is empty")
                val requestId = call.request.headers["X-Request-Id"]!!
                val started = System.nanoTime()
                val vr = try {
                    runtime.speech.transcribeWav(bytes)
                } catch (e: Throwable) {
                    runtime.log.error("voice_asr_failed", e, requestId = requestId)
                    throw ApiException(HttpStatusCode.UnprocessableEntity, "asr_failed", e.message ?: "speech recognition failed")
                }
                val asrMs = (System.nanoTime() - started) / 1e6
                call.response.headers.append("X-ASR-Ms", String.format(java.util.Locale.US, "%.1f", asrMs))
                call.respond(toJson(mapOf(
                    "transcript" to vr.transcript,
                    "identityStatus" to vr.identity.status.name,
                    "userId" to vr.identity.userId,
                    "speechMs" to vr.speechMs,
                    "asrMs" to asrMs,
                    "timings" to vr.timings,
                )))
            }

            post("/voice") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.requestLimiter.allow("voice:${p.deviceId}")) throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many requests")
                call.requireReplay(runtime, p)
                runtime.cancelActiveSpeech(p.userId ?: p.deviceId)
                if (!runtime.speech.isReady()) throw ApiException(HttpStatusCode.ServiceUnavailable, "speech_unavailable", "speech models are not loaded")
                val bytes = call.receiveBytesLimited(15 * 1024 * 1024)
                if (bytes.size < 1000) throw ApiException(HttpStatusCode.BadRequest, "audio_too_short", "WAV is empty")
                val requestId = call.request.headers["X-Request-Id"]!!
                val vr = try { runtime.speech.transcribeWav(bytes) } catch (e: Throwable) {
                    runtime.log.error("voice_asr_failed", e, requestId = requestId)
                    throw ApiException(HttpStatusCode.UnprocessableEntity, "asr_failed", e.message ?: "speech recognition failed")
                }
                if (vr.transcript.isBlank()) {
                    call.respond(CoreResult(
                        requestId = requestId, status = CoreStatus.OK,
                        text = "Не расслышал запрос. Попробуйте ещё раз.",
                        transcript = "", identityStatus = vr.identity.status,
                        processingState = "done", metrics = vr.timings,
                    ))
                    return@post
                }
                val userId = if (vr.identity.status == IdentityStatus.RECOGNIZED) vr.identity.userId else null
                val authLevel = if (userId != null) AuthLevel.VOICE else AuthLevel.DEVICE
                val providedSession = call.request.queryParameters["sessionId"]
                val sessionId = call.sessionFor(runtime, p, providedSession, vr.identity.status, authLevel, userId, create = true)!!
                runtime.traces.begin(
                    requestId, userId ?: p.userId, p.deviceId, sessionId,
                    runtime.availableToolNames(p), runtime.llm.activeProvider()?.model.orEmpty(),
                    origin = "http_voice",
                )
                runtime.traces.stage(requestId, "transcribed")
                runtime.updateServerState(stage = ServerStage.THINKING, phrase = vr.transcript)
                val request = CoreRequest(
                    requestId = requestId,
                    correlationId = requestId,
                    sessionId = sessionId,
                    deviceId = p.deviceId,
                    principal = p,
                    speakerIdentity = vr.identity,
                    authenticationLevel = authLevel,
                    effectiveUserId = userId,
                    inputType = InputType.AUDIO,
                    content = vr.transcript,
                    timestamp = System.currentTimeMillis(),
                    locale = "ru-RU",
                    timezone = runtime.zone().id,
                    origin = "http_voice",
                    capabilities = emptySet(),
                    executionDeadline = System.currentTimeMillis() + 45_000,
                )
                val result = try {
                    runtime.orchestrator.handle(
                        request, wantAudio = true,
                        onTool = { name -> runtime.updateServerState(stage = ServerStage.TOOL, tool = name) },
                        onToolDone = { _, _ -> runtime.updateServerState(stage = ServerStage.THINKING) },
                    )
                } catch (e: Throwable) {
                    runtime.updateServerState(stage = ServerStage.ERROR, error = e.message?.take(120) ?: "error")
                    runtime.traces.finish(
                        requestId, status = "error", error = e.message?.take(160),
                        model = runtime.llm.activeProvider()?.model.orEmpty(),
                        reasoning = runtime.llm.reasoningFor(requestId),
                    )
                    throw e
                }
                val usage = runtime.llm.usageFor(requestId)
                runtime.traces.finish(
                    requestId, route = result.route.orEmpty(),
                    model = runtime.llm.activeProvider()?.model.orEmpty(),
                    reasoning = runtime.llm.reasoningFor(requestId),
                    tokensIn = usage.first, tokensOut = usage.second,
                    status = result.status.name.lowercase(), error = result.error?.code,
                )
                runtime.updateServerState(
                    stage = when {
                        result.status == CoreStatus.ERROR -> ServerStage.ERROR
                        result.requiresConfirmation -> ServerStage.CONFIRM
                        else -> ServerStage.IDLE
                    },
                    reply = result.text.orEmpty(),
                    error = result.error?.code,
                )
                call.respond(result.copy(metrics = result.metrics + vr.timings + ("speechMs" to vr.speechMs)))
            }

            post("/confirm") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) {
                    throw ApiException(HttpStatusCode.Forbidden, "user_token_required", "PIN-authenticated user token required")
                }
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<ConfirmRequest>(16 * 1024)
                val result = runtime.orchestrator.confirm(body.confirmationId, p, body.approve)
                runtime.updateServerState(
                    stage = if (result.status == CoreStatus.ERROR) ServerStage.ERROR else ServerStage.IDLE,
                    reply = result.text.orEmpty(),
                    error = result.error?.code,
                )
                call.respond(result)
            }

            get("/status") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val speech = runtime.speech.status()
                val diag = runtime.diagnostics()
                val metrics = runtime.metrics.snapshot()
                call.respond(StatusResponse(
                    version = runtime.version,
                    apiVersion = runtime.apiVersion,
                    serverId = runtime.tlsFingerprint,
                    uptimeS = (System.currentTimeMillis() - runtime.startedAt) / 1000,
                    deviceId = p.deviceId,
                    userId = p.userId,
                    role = p.role,
                    authLevel = p.authLevel,
                    speech = mapOf(
                        "asr" to speech.asrLoaded.toString(), "tts" to speech.ttsLoaded.toString(),
                        "speaker" to speech.speakerLoaded.toString(), "streamingAsr" to speech.streamingAsrLoaded.toString(),
                        "ttsEngine" to speech.ttsEngine, "ttsModel" to speech.ttsModel,
                        "ttsVoice" to speech.voice, "ttsVoices" to speech.ttsVoices.toString(),
                        "error" to (speech.error ?: ""),
                    ),
                    database = mapOf(
                        "schema" to runtime.store.schemaVersion().toString(),
                        "integrity" to (diag["databaseMessages"]?.toString() ?: ""),
                        "messages" to (diag["databaseMessages"]?.toString() ?: "0"),
                    ),
                    queueDepth = runtime.scheduler.queueDepth(),
                    backgroundStopped = runtime.scheduler.isStopped(),
                    metrics = mapOf(
                        "requests" to (metrics["counters"] as? Map<*, *>)?.get("requests.total").toString(),
                        "lastRequestMs" to (metrics["gauges"] as? Map<*, *>)?.get("last.request_ms").toString(),
                    ),
                ))
            }

            /**
             * Portable-client handshake: API version, server identity, the
             * capabilities of this installation and the tools granted to the
             * presented token. A client must not assume a mode that is absent.
             */
            get("/capabilities") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val speech = runtime.speech.status()
                val tools = runtime.integrations.tools(p, p.userId, p.deviceId)
                val admin = p.role == Role.ADMIN && p.userId != null
                val features = buildList {
                    add("text_query")
                    add("stream_query")
                    add("voice_upload")
                    add("confirmation")
                    add("tools")
                    add("integrations")
                    if (speech.streamingAsrLoaded) add("streaming_voice")
                    if (p.userId != null) add("traces")
                    if (admin) {
                        add("server_overview")
                        add("server_state")
                        add("server_summary")
                        add("server_logs")
                        add("admin_traces")
                        add("wake_control")
                    }
                    if (p.authLevel == AuthLevel.STRONG) add("admin_write")
                }
                call.respond(ServerCapabilitiesResponse(
                    apiVersion = runtime.apiVersion,
                    serverVersion = runtime.version,
                    serverId = runtime.tlsFingerprint,
                    role = p.role.name,
                    authLevel = p.authLevel.name,
                    userId = p.userId,
                    deviceId = p.deviceId,
                    input = mapOf(
                        "text" to true,
                        "voice" to speech.asrLoaded,
                        "streamingVoice" to speech.streamingAsrLoaded,
                    ),
                    features = features,
                    limits = mapOf(
                        "maxTextChars" to 4000L,
                        "maxAudioBytes" to (15L * 1024 * 1024),
                        "maxRequestMs" to 45_000L,
                        "maxStreamMs" to 60_000L,
                    ),
                    tools = tools.map { it.id }.sorted(),
                ))
            }

            /** Debug/diagnostic view of the tools the assistant may call now. */
            get("/tools") {
                val p = call.requirePrincipal(runtime) ?: return@get
                call.respond(ToolsResponse(runtime.integrations.tools(p, p.userId, p.deviceId)))
            }

            get("/llm/status") {
                call.requirePrincipal(runtime) ?: return@get
                call.respond(runtime.llm.userStatus())
            }

            get("/tts/status") {
                call.requirePrincipal(runtime) ?: return@get
                call.respond(runtime.speech.ttsGateway.statusJson())
            }

            post("/tts/sample") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.requestLimiter.allow("tts-sample:${p.deviceId}")) {
                    throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many TTS samples")
                }
                val body = call.receiveLimitedJson<TtsTestRequest>(16 * 1024)
                if (body.text.isBlank() || body.text.length > 1000) {
                    throw ApiException(HttpStatusCode.BadRequest, "bad_text", "text must be 1..1000 chars")
                }
                val sampleEngine = body.engine?.takeIf { it.isNotBlank() }
                    ?: runtime.speech.ttsGateway.currentEngine().ifBlank { "silero" }
                val chunk = runtime.speech.ttsGateway.sample(
                    body.text, sampleEngine, body.voice,
                    body.speed ?: 1f, body.sampleRate,
                )
                call.response.headers.append("X-TTS-Engine", chunk.engine)
                call.response.headers.append("X-TTS-Voice", chunk.voice)
                call.response.headers.append("X-TTS-Sample-Rate", chunk.sampleRate.toString())
                call.response.headers.append("X-TTS-Audio-Ms", String.format(java.util.Locale.US, "%.1f", chunk.audioMs))
                call.response.headers.append("X-TTS-Total-Ms", String.format(java.util.Locale.US, "%.1f", chunk.totalMs))
                call.response.headers.append(
                    "X-TTS-RTF",
                    String.format(
                        java.util.Locale.US, "%.4f",
                        if (chunk.audioMs > 0) chunk.totalMs / chunk.audioMs else 0.0,
                    ),
                )
                call.respondBytes(chunk.wav, ContentType.parse("audio/wav"))
            }

            get("/tts/config") {
                call.requireAdmin(runtime)
                call.respond(toJson(runtime.speech.ttsGateway.currentConfig()))
            }

            get("/traces") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 30
                val list = runtime.traces.listForUser(p.userId, limit)
                call.respond(list)
            }

            get("/admin/traces") {
                call.requireAdmin(runtime)
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 100
                call.respond(runtime.traces.listAll(limit))
            }

            post("/tts/config") {
                val p = call.requireAdminStrong(runtime)
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<dev.afina.core.tts.TtsConfig>(32 * 1024)
                val caps = runtime.speech.ttsGateway.updateConfig(body)
                call.respond(toJson(mapOf(
                    "updated" to true,
                    "engine" to caps.engine,
                    "model" to caps.model,
                    "voices" to caps.voices.size,
                    "status" to runtime.speech.ttsGateway.statusJson(),
                )))
            }

            post("/llm/check") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (!runtime.requestLimiter.allow("llmcheck:${p.deviceId}")) {
                    throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many checks")
                }
                call.requireReplay(runtime, p)
                call.respond(toJson(runtime.llm.checkActive()))
            }

            get("/memory") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val space = call.request.queryParameters["space"] ?: "personal"
                val decision = memoryDecision(runtime, p, space, Operation.READ, Risk.LOW)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "bad_space", "space must be personal, family or assistant")
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val owner = if (space == "personal") p.userId else null
                val records = runtime.store.listMemory(space, owner, 200)
                call.respond(MemoryListResponse(space, records))
            }

            post("/memory") {
                val p = call.requirePrincipal(runtime) ?: return@post
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<MemoryAddRequest>(32 * 1024)
                if (body.content.isBlank() || body.content.length > 4000) throw ApiException(HttpStatusCode.BadRequest, "bad_content", "content must be 1..4000 chars")
                val decision = memoryDecision(runtime, p, body.space, Operation.WRITE, Risk.LOW)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "bad_space", "unknown memory space")
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val owner = if (body.space == "personal") p.userId else null
                val now = System.currentTimeMillis()
                val item = if (body.space == "personal" && owner != null) {
                    val key = "manual:" + body.type.take(24).lowercase() + ":" +
                        body.content.lowercase().replace('ё', 'е').replace(Regex("[^а-яa-z0-9]+"), "-").trim('-').take(80)
                    val applied = runtime.memoryManager.apply(owner, MemoryCandidate(
                        id = "cand_" + runtime.store.random(12), space = "personal", ownerUserId = owner,
                        type = body.type.take(32), recordKey = key, content = body.content,
                        structured = null, confidence = body.confidence.coerceIn(0f, 1f), salience = 0.7f,
                        sensitivity = MemorySensitivity.NORMAL, origin = MemoryOrigin.USER_STATED,
                        sourceId = "src_api_" + runtime.store.random(6), createdAt = now,
                    ))
                    if (applied.recordId == null) {
                        throw ApiException(HttpStatusCode.Conflict, "memory_rejected", applied.reason)
                    }
                    runtime.memoryRepository.getItem(applied.recordId)
                } else {
                    val newId = runtime.memoryRepository.insertItem(MemoryItem(
                        id = "mem_" + runtime.store.random(12), space = body.space, ownerUserId = owner,
                        type = body.type.take(32), recordKey = "manual:" + runtime.store.random(8),
                        content = body.content, sourceId = "src_api", confidence = body.confidence.coerceIn(0f, 1f),
                        salience = 0.6f, sensitivity = MemorySensitivity.NORMAL, origin = MemoryOrigin.USER_STATED,
                        status = MemoryStatus.ACTIVE, version = 1, createdAt = now, updatedAt = now,
                        validFrom = now, validTo = body.expiresAt, lastVerified = now,
                        contextAllowed = true, cloudAllowed = true,
                    ))
                    runtime.memoryRepository.getItem(newId)
                }
                if (item != null) {
                    runtime.memoryRepository.index(item.id, item.content)
                    runtime.memoryRetrieval.index(item)
                    runtime.events.publish("MemoryUpdated", mapOf("space" to body.space, "recordId" to item.id), persistent = true)
                    call.respond(item)
                } else {
                    call.respond(toJson(mapOf("created" to true)))
                }
            }

            delete("/memory/{id}") {
                val p = call.requirePrincipal(runtime) ?: return@delete
                call.requireReplay(runtime, p)
                val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                val space = call.request.queryParameters["space"] ?: "personal"
                val decision = memoryDecision(runtime, p, space, Operation.DELETE, Risk.HIGH)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "bad_space", "unknown memory space")
                if (!decision.allowed) {
                    if (decision.requiresConfirmation) throw ApiException(HttpStatusCode.Forbidden, "step_up_required", decision.reason)
                    throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                }
                val owner = if (space == "personal") p.userId else null
                val ok = runtime.memoryRepository.deleteCascade(id, p.userId ?: p.deviceId)
                if (ok) runtime.events.publish("MemoryUpdated", mapOf("space" to space, "deleted" to id), persistent = true)
                call.respond(toJson(mapOf("deleted" to ok)))
            }

            get("/memory/items") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val space = call.request.queryParameters["space"] ?: "personal"
                val decision = memoryDecision(runtime, p, space, Operation.READ, Risk.LOW)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "bad_space", "space must be personal, family or assistant")
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val owner = if (space == "personal") p.userId else null
                val items = runtime.memoryRepository.listItems(space, owner,
                    setOf(MemoryStatus.ACTIVE, MemoryStatus.DISPUTED), 500)
                call.respond(MemoryItemsResponse(space, items))
            }

            get("/memory/search") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val query = call.request.queryParameters["q"]?.trim().orEmpty()
                if (query.isBlank()) throw ApiException(HttpStatusCode.BadRequest, "empty_query", "q is required")
                val space = call.request.queryParameters["space"] ?: "personal"
                if (space == "personal" && p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "personal search needs a user")
                val decision = memoryDecision(runtime, p, space, Operation.READ, Risk.LOW)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "bad_space", "bad space")
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val results = if (space == "personal")
                    runtime.memoryRetrieval.search(p.userId!!, query, "personal", 20, includeFamily = true)
                else runtime.memoryRetrieval.search(p.userId ?: "", query, space, 20)
                call.respond(MemorySearchResponse(query, results))
            }

            get("/memory/history") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                val cid = call.request.queryParameters["conversationId"]
                    ?: call.request.queryParameters["sessionId"]?.let {
                        runtime.store.conversationForSession(it, p.userId, p.deviceId)
                            ?: throw ApiException(HttpStatusCode.Forbidden, "session_mismatch", "session belongs to another user or device")
                    }
                    ?: throw ApiException(HttpStatusCode.BadRequest, "conversation_required", "conversationId or sessionId required")
                val messages = runtime.store.history(cid, p.userId, 200)
                .map { HistoryMessageDto(it.first, it.second, it.third) }
                call.respond(HistoryResponse(cid, messages))
            }

            post("/memory/context-preview") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                val body = call.receiveLimitedJson<ContextPreviewRequest>(16 * 1024)
                if (body.query.isBlank()) throw ApiException(HttpStatusCode.BadRequest, "empty_query", "query required")
                val synthetic = CoreRequest(
                    requestId = "preview-" + UUID.randomUUID(), correlationId = "preview",
                    sessionId = call.request.queryParameters["sessionId"], deviceId = p.deviceId,
                    principal = p, speakerIdentity = null, authenticationLevel = p.authLevel,
                    effectiveUserId = p.userId, inputType = InputType.TEXT, content = body.query,
                    timestamp = System.currentTimeMillis(), locale = "ru-RU", timezone = runtime.zone().id,
                    origin = "context_preview", capabilities = emptySet(),
                    executionDeadline = System.currentTimeMillis() + 5_000,
                )
                call.respond(runtime.contextBuilder.build(synthetic, body.purpose))
            }

            get("/memory/stats") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                val personal = runtime.memoryRepository.listItems("personal", p.userId,
                    setOf(MemoryStatus.ACTIVE), 100_000).size
                val family = runtime.memoryRepository.listItems("family", null,
                    setOf(MemoryStatus.ACTIVE), 100_000).size
                call.respond(MemoryStatsResponse(personal, family,
                    runtime.memoryRepository.countJobs(),
                    runtime.memoryRepository.countEmbeddings(runtime.embeddingModel.id),
                    runtime.embeddingModel.id))
            }
            get("/memory/candidates") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.respond(runtime.memoryRepository.listCandidates(p.userId))
            }

            post("/memory/candidates/{id}/approve") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.requireReplay(runtime, p)
                val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                val candidate = runtime.memoryRepository.getCandidate(id, p.userId)
                    ?: throw ApiException(HttpStatusCode.NotFound, "candidate_not_found", "candidate not found")
                val decision = memoryDecision(runtime, p, "personal", Operation.WRITE, Risk.LOW)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "bad_space", "bad space")
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val approved = candidate.copy(origin = MemoryOrigin.USER_STATED, confidence = 1.0f,
                    sourceId = "candidate:approved", createdAt = System.currentTimeMillis())
                val applied = runtime.memoryManager.apply(p.userId, approved)
                if (applied.recordId == null) throw ApiException(HttpStatusCode.Conflict, "memory_rejected", applied.reason)
                runtime.memoryRepository.deleteCandidate(id, p.userId)
                call.respond(toJson(mapOf("approved" to true, "recordId" to applied.recordId)))
            }

            delete("/memory/candidates/{id}") {
                val p = call.requirePrincipal(runtime) ?: return@delete
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.requireReplay(runtime, p)
                val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                call.respond(toJson(mapOf("rejected" to runtime.memoryRepository.deleteCandidate(id, p.userId))))
            }

            get("/memory/conflicts") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.respond(toJson(runtime.memoryRepository.listConflicts(p.userId)))
            }

            post("/memory/conflicts/{id}") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.requireReplay(runtime, p)
                val decision = memoryDecision(runtime, p, "personal", Operation.WRITE, Risk.LOW)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "bad_space", "bad space")
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                val body = call.receiveLimitedJson<ConflictResolveRequest>(8 * 1024)
                val applied = runtime.memoryManager.resolveConflict(p.userId, id, body.keep)
                if (applied.recordId == null) {
                    throw ApiException(HttpStatusCode.Conflict, "conflict_not_resolved", applied.reason)
                }
                call.respond(toJson(mapOf("resolved" to true, "action" to applied.action, "recordId" to applied.recordId)))
            }

            get("/profile") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.respond(ProfileResponse(p.userId, runtime.memoryRepository.listAttributes(p.userId)))
            }

            get("/projects") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.respond(ProjectsResponse(p.userId, runtime.memoryRepository.listProjects(p.userId)))
            }

            get("/memory/policy") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                val space = call.request.queryParameters["space"] ?: "personal"
                val category = call.request.queryParameters["category"] ?: "NORMAL"
                val (context, cloud, auto) = runtime.memoryRepository.getPolicy(p.userId, space, category)
                call.respond(toJson(mapOf(
                    "space" to space, "category" to category,
                    "contextAllowed" to context, "cloudAllowed" to cloud, "autoExtract" to auto,
                )))
            }

            put("/memory/policy") {
                val p = call.requirePrincipal(runtime) ?: return@put
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<MemoryPolicyRequest>(16 * 1024)
                runtime.memoryRepository.setPolicy(p.userId, body.space, body.category,
                    body.contextAllowed, body.cloudAllowed, body.autoExtract)
                call.respond(toJson(mapOf("updated" to true)))
            }

            post("/memory/extract") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<MemoryExtractRequest>(16 * 1024)
                val conv = body.conversationId
                    ?: runtime.store.conversationForSession(call.request.queryParameters["sessionId"], p.userId, p.deviceId)
                    ?: throw ApiException(HttpStatusCode.BadRequest, "conversation_required", "conversation not found")
                val job = runtime.memoryExtraction.enqueue(p.userId, conv)
                call.respond(MemoryExtractResponse(job))
            }

            post("/memory/process") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.role != Role.ADMIN) throw ApiException(HttpStatusCode.Forbidden, "admin_required", "admin required")
                val processed = runtime.memoryExtraction.processDue()
                call.respond(MemoryExtractResponse(null, processed))
            }

            post("/memory/export") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<BackupPasswordRequest>(16 * 1024)
                val result = runtime.memoryBackup.exportUser(p.userId, body.password)
                call.respond(BackupArchiveResponse(
                    runtime.memoryBackup.encodeForApi(result), result.sha256, result.counts,
                ))
            }

            post("/memory/import") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user required")
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<BackupImportRequest>(64 * 1024 * 1024 / 2)
                val counts = try {
                    runtime.memoryBackup.importUser(p.userId, runtime.memoryBackup.decodeFromApi(body.dataBase64), body.password)
                } catch (e: Exception) {
                    throw ApiException(HttpStatusCode.BadRequest, "bad_backup", "archive is corrupt or password is wrong")
                }
                call.respond(RestoreResponse(counts))
            }

            get("/memory/export") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                call.respond(runtime.memory.export(p.userId))
            }

            get("/shopping") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val scope = call.request.queryParameters["scope"] ?: "personal"
                val decision = if (scope == "family")
                    runtime.permissions.check(p, null, Operation.READ, ResourceRef("shopping_family"))
                else runtime.permissions.check(p, null, Operation.READ,
                    ResourceRef("shopping_personal", ownerUserId = p.userId))
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val owner = if (scope == "personal") p.userId else null
                val items = runtime.store.listShopping(scope, owner, includeDone = false)
                    .map { ShoppingItemDto(it.id, it.name, it.quantity, it.done) }
                call.respond(ShoppingResponse(scope, items))
            }

            get("/reminders") {
                val p = call.requirePrincipal(runtime) ?: return@get
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val decision = runtime.permissions.check(p, null, Operation.READ,
                    ResourceRef("reminder", ownerUserId = p.userId))
                if (!decision.allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", decision.reason)
                val reminders = runtime.store.listTasks(p.userId, "reminder")
                    .mapNotNull { task ->
                        val text = try {
                            appJson.parseToJsonElement(task.payload).jsonObject["text"]?.jsonPrimitive?.content
                        } catch (_: Throwable) { null } ?: return@mapNotNull null
                        ReminderDto(task.taskId, text, task.scheduledAt, task.status)
                    }
                call.respond(reminders)
            }

            // ------------------------------------------------------ client tasks

            post("/client/tasks") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val body = call.receiveLimitedJson<ClientTasksRequest>(128 * 1024)
                runtime.store.upsertClientTasks(userId, p.deviceId, body.tasks)
                call.respond(ClientTasksSyncResponse(body.tasks.size, p.deviceId))
            }

            get("/client/tasks") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val deviceId = call.request.queryParameters["deviceId"]
                    ?.takeIf { it.isNotBlank() && it != p.deviceId }
                if (deviceId != null) {
                    throw ApiException(HttpStatusCode.Forbidden, "device_mismatch", "only the current device is allowed")
                }
                call.respond(ClientTasksResponse(runtime.store.listClientTasks(userId, p.deviceId)))
            }

            // ------------------------------------------------------ integrations
            // Strictly per-user: the administrator never sees another user's
            // installed modules, settings or secrets.

            get("/integrations") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                call.respond(IntegrationsResponse(runtime.integrations.list(userId)))
            }

            get("/integrations/catalog") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val userId = p.userId ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                call.respond(runtime.registry.catalog(userId))
            }

            post("/integrations/catalog/{id}/install") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val userId = p.userId ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                call.requireReplay(runtime, p)
                val result = runtime.registry.installFromCatalog(userId, call.parameters["id"].orEmpty())
                if (!result.installed) throw ApiException(HttpStatusCode.BadRequest, "install_failed", result.message)
                runtime.refreshToolAdapters()
                call.respond(result)
            }

            post("/integrations/registry") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val userId = p.userId ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val body = call.receiveLimitedJson<RegistryRequest>(8 * 1024)
                if (!runtime.registry.addRegistry(body.url)) {
                    throw ApiException(HttpStatusCode.BadRequest, "bad_registry_url", "нужен публичный https-реестр")
                }
                call.respond(runtime.registry.catalog(userId, force = true))
            }

            post("/integrations/install") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val body = call.receiveLimitedJson<InstallPackageRequest>(8 * 1024 * 1024)
                val bytes = try {
                    Base64.getDecoder().decode(body.packageBase64)
                } catch (_: Throwable) {
                    throw ApiException(HttpStatusCode.BadRequest, "bad_package", "packageBase64 is not valid base64")
                }
                val result = runtime.moduleInstaller.installFromZip(bytes, body.official, body.signature, userId)
                if (!result.ok) {
                    throw ApiException(HttpStatusCode.BadRequest, "install_failed", result.message)
                }
                runtime.refreshToolAdapters()
                call.respond(InstallResponse(true, result.message, result.manifest?.id, result.signatureOk))
            }

            post("/integrations/install-url") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val body = call.receiveLimitedJson<InstallFromUrlRequest>(16 * 1024)
                val result = runtime.registry.installFromUrl(
                    userId, body.manifestUrl, body.packageUrl, body.sha256, body.signature, body.official,
                )
                if (!result.installed) {
                    throw ApiException(HttpStatusCode.BadRequest, "install_failed", result.message)
                }
                runtime.refreshToolAdapters()
                call.respond(result)
            }

            patch("/integrations/{id}") {
                val p = call.requirePrincipal(runtime) ?: return@patch
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val id = call.parameters["id"]
                    ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "module id required")
                val body = call.receiveLimitedJson<IntegrationPatchRequest>(32 * 1024)
                if (body.settings != null) {
                    val updated = runtime.integrations.updateSettings(userId, id, body.settings as? JsonObject ?: JsonObject(emptyMap()))
                        ?: throw ApiException(HttpStatusCode.NotFound, "module_not_found", "module is not installed")
                    if (body.enabled == null) {
                        call.respond(updated)
                        return@patch
                    }
                }
                val enabled = body.enabled
                if (enabled == null && body.settings == null) {
                    throw ApiException(HttpStatusCode.BadRequest, "nothing_to_update", "enabled or settings is required")
                }
                val updated = if (enabled != null) {
                    runtime.integrations.setEnabled(userId, id, enabled)
                        ?: throw ApiException(HttpStatusCode.NotFound, "module_not_found", "module is not installed")
                } else {
                    runtime.integrations.list(userId).firstOrNull { it.id == id }
                        ?: throw ApiException(HttpStatusCode.NotFound, "module_not_found", "module is not installed")
                }
                call.respond(updated)
            }

            post("/integrations/{id}/health") {
                val p = call.requirePrincipal(runtime) ?: return@post
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val id = call.parameters["id"]
                    ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "module id required")
                val health = runtime.integrations.health(userId, id)
                    ?: throw ApiException(HttpStatusCode.NotFound, "module_not_found", "module is not installed")
                call.respond(health)
            }

            delete("/integrations/{id}") {
                val p = call.requirePrincipal(runtime) ?: return@delete
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val id = call.parameters["id"]
                    ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "module id required")
                val module = runtime.toolRuntime.module(id)
                    ?: throw ApiException(HttpStatusCode.NotFound, "module_not_found", "module is not installed")
                if (module.manifest.type == "builtin") {
                    throw ApiException(HttpStatusCode.BadRequest, "builtin_cannot_remove", "builtin modules can only be disabled")
                }
                if (module.manifest.type == "device") {
                    throw ApiException(HttpStatusCode.BadRequest, "device_cannot_remove", "device module is built into the client")
                }
                val userId = p.userId!!
                if (!runtime.toolRuntime.isInstalledFor(userId, id)) {
                    throw ApiException(HttpStatusCode.NotFound, "module_not_found", "module is not installed")
                }
                runtime.store.deleteIntegrationSecrets(userId, id)
                runtime.store.deleteUserIntegration(userId, id)
                if (module.manifest.type == "host") runtime.store.setSetting("catalog_installed:$userId:$id", "0")
                val removedPackage = runtime.store.listUsers().none { runtime.toolRuntime.isInstalledFor(it.userId, id) }
                if (removedPackage) runtime.moduleInstaller.remove(id)
                runtime.refreshToolAdapters()
                call.respond(toJson(mapOf("removed" to true, "packageRemoved" to removedPackage)))
            }

            get("/integrations/{id}/oauth/start") {
                val p = call.requirePrincipal(runtime) ?: return@get
                val userId = p.userId
                    ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                val id = call.parameters["id"]
                    ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "module id required")
                val module = runtime.toolRuntime.module(id)
                    ?: throw ApiException(HttpStatusCode.NotFound, "module_not_found", "module is not installed")
                if (!runtime.toolRuntime.isModuleEnabled(userId, id)) {
                    throw ApiException(HttpStatusCode.Conflict, "module_required", "Установите и включите модуль.")
                }
                val base = runtime.store.getSetting("public_base_url")
                    ?.takeIf { it.isNotBlank() }
                val result = runtime.oauth.start(userId, module.manifest, base.orEmpty().trimEnd('/'))
                val error = result["error"]?.jsonPrimitive?.contentOrNull
                if (!error.isNullOrBlank()) {
                    throw ApiException(HttpStatusCode.BadRequest, error,
                        result["message"]?.jsonPrimitive?.contentOrNull ?: error)
                }
                call.respond(result)
            }

            /** Provider redirect target. State binds the user; no bearer token here. */
            get("/oauth/callback/{id}") {
                val id = call.parameters["id"]
                    ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "module id required")
                val providerError = call.request.queryParameters["error"]
                if (!providerError.isNullOrBlank()) {
                    call.respondText(oauthHtml(false, "Провайдер отклонил доступ: $providerError"), ContentType.Text.Html)
                    return@get
                }
                val code = call.request.queryParameters["code"]
                val state = call.request.queryParameters["state"]
                if (code.isNullOrBlank() || state.isNullOrBlank()) {
                    call.respondText(oauthHtml(false, "В ответе нет code/state."), ContentType.Text.Html)
                    return@get
                }
                val result = runtime.oauth.callback(id, code, state)
                call.respondText(oauthHtml(result.ok, result.message), ContentType.Text.Html)
            }

            /**
             * Explicit tool call for the mobile UI (mail list/delete/undo).
             * Permissions, allowlist and confirmation are the same as for the LLM.
             */
            post("/tools/execute") {
                val p = call.requirePrincipal(runtime) ?: return@post
                if (p.userId == null) throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                if (!runtime.requestLimiter.allow("tool-exec:${p.deviceId}")) {
                    throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many tool calls")
                }
                call.requireReplay(runtime, p)
                val body = call.receiveLimitedJson<ToolExecuteRequest>(64 * 1024)
                if (body.toolId.isBlank()) {
                    throw ApiException(HttpStatusCode.BadRequest, "tool_required", "toolId is required")
                }
                val requestId = call.request.headers["X-Request-Id"]!!
                val result = runtime.toolRuntime.execute(
                    principal = p,
                    toolId = body.toolId,
                    args = body.args as? JsonObject ?: JsonObject(emptyMap()),
                    requestId = requestId,
                    sessionId = null,
                    confirmed = body.confirmed,
                )
                call.respond(ToolExecuteResponse(
                    ok = result.ok,
                    text = result.text,
                    data = result.data,
                    errorCode = result.errorCode,
                    needsConfirmation = result.needsConfirmation,
                    confirmationPrompt = result.confirmationPrompt,
                ))
            }

            route("/server") {
                get("/summary") {
                    val p = call.requireAdmin(runtime)
                    val diag = runtime.diagnostics()
                    val speech = runtime.speech.status()
                    val llm = runtime.llm.userStatus()
                    val midnight = java.time.LocalDate.now()
                        .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                    val devices = runtime.store.listDeviceRuntime().map { d ->
                        ServerDeviceDto(
                            deviceId = d.deviceId, name = d.name, role = d.role.name,
                            ownerUserId = d.ownerUserId, appVersion = d.appVersion,
                            lastSeen = d.lastSeen, capabilities = d.capabilitiesJson,
                        )
                    }
                    call.respond(ServerSummaryResponse(
                        version = runtime.version,
                        apiVersion = runtime.apiVersion,
                        serverId = runtime.tlsFingerprint,
                        uptimeS = (System.currentTimeMillis() - runtime.startedAt) / 1000,
                        health = "ok",
                        schemaVersion = runtime.store.schemaVersion(),
                        processRamMb = (diag["processRamMb"] as? Int) ?: 0,
                        ramUsedMb = (diag["ramUsedMb"] as? Int) ?: 0,
                        ramTotalMb = (diag["ramTotalMb"] as? Int) ?: 0,
                        batteryLevel = (diag["batteryLevel"] as? Int) ?: -1,
                        batteryTempC = (diag["batteryTempC"] as? Double) ?: -1.0,
                        thermal = diag["thermalStatus"]?.toString().orEmpty(),
                        queueDepth = (diag["queueDepth"] as? Int) ?: 0,
                        devicesConnected = (diag["devicesConnected"] as? Int) ?: 0,
                        toolCallsToday = runtime.toolRuntime.callsSince(midnight),
                        speech = mapOf(
                            "engine" to speech.ttsEngine,
                            "model" to speech.ttsModel,
                            "voice" to speech.voice,
                            "ttsLoaded" to speech.ttsLoaded.toString(),
                            "asrLoaded" to speech.asrLoaded.toString(),
                            "sampleRate" to runtime.speech.ttsGateway.currentConfig().sampleRate.toString(),
                            "error" to (speech.error ?: ""),
                        ),
                        llm = mapOf(
                            "provider" to llm["providerId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "model" to llm["model"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "mode" to llm["modeLabel"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "state" to llm["state"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "spendToday" to llm["spendToday"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        ),
                        users = runtime.store.listUsers().map {
                            ServerUserDto(it.userId, it.displayName, it.role.name, it.status, it.createdBy)
                        },
                        devices = devices,
                        modules = runtime.toolRuntime.modules().map { module ->
                            ServerModuleDto(
                                id = module.manifest.id,
                                name = module.manifest.name,
                                version = module.manifest.version,
                                type = module.manifest.type,
                                official = module.manifest.official,
                            )
                        },
                    ))
                }

                /**
                 * One stable snapshot for the panel and third-party clients:
                 * overall health, explainable issues with an action page, live
                 * speech/model/wake state, paired clients and the last failure.
                 */
                get("/overview") {
                    val p = call.requireAdmin(runtime)
                    val userId = p.userId
                        ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                    val diag = runtime.diagnostics()
                    val speech = runtime.speech.status()
                    val llm = runtime.llm.userStatus()
                    val wake = runtime.wakeState.value
                    val wakeEnabled = runtime.settings.getBool("wake_enabled")
                    val integrations = runtime.integrations.list(userId)
                    val devices = runtime.store.listDeviceRuntime().map { d ->
                        val tools = runCatching {
                            appJson.parseToJsonElement(d.capabilitiesJson.orEmpty())
                                .jsonObject["deviceTools"]?.jsonArray?.size ?: 0
                        }.getOrDefault(0)
                        ServerConnectionDto(
                            deviceId = d.deviceId,
                            name = d.name,
                            role = d.role.name,
                            ownerUserId = d.ownerUserId,
                            appVersion = d.appVersion,
                            lastSeen = d.lastSeen,
                            online = runtime.deviceHub?.isConnected(d.deviceId) == true,
                            tools = tools,
                        )
                    }
                    val llmState = llm["state"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val issues = buildList {
                        if (!speech.asrLoaded || !speech.ttsLoaded) {
                            add(ServerIssueDto(
                                id = "speech",
                                area = "speech",
                                severity = if (speech.error != null) "error" else "warning",
                                title = "Речь не готова",
                                detail = speech.error ?: "Модели распознавания и синтеза ещё загружаются",
                                action = "speech",
                            ))
                        } else if (!speech.error.isNullOrBlank()) {
                            add(ServerIssueDto(
                                id = "speech",
                                area = "speech",
                                severity = "warning",
                                title = "Ошибка речевых модулей",
                                detail = speech.error.orEmpty(),
                                action = "speech",
                            ))
                        }
                        if (llmState != "available") {
                            val detail = llm["lastError"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                .ifBlank { llmStateLabel(llmState) }
                            add(ServerIssueDto(
                                id = "llm",
                                area = "llm",
                                severity = if (llmState in setOf("unavailable", "offline")) "error" else "warning",
                                title = "Языковая модель: ${llmStateLabel(llmState)}",
                                detail = detail,
                                action = "llm",
                            ))
                        }
                        if (wakeEnabled && (wake.state == dev.afina.core.wake.WakeState.ERROR || wake.lastError.isNotBlank())) {
                            add(ServerIssueDto(
                                id = "wake",
                                area = "wake",
                                severity = "warning",
                                title = "Голосовая активация остановлена",
                                detail = wake.lastError.ifBlank { "Проверьте микрофон и настройки Афины" },
                                action = "wake",
                            ))
                        }
                        integrations.forEach { module ->
                            if (!module.enabled) return@forEach
                            if (!module.lastError.isNullOrBlank()) {
                                add(ServerIssueDto(
                                    id = "integration:${module.id}",
                                    area = "integrations",
                                    severity = "error",
                                    title = "«${module.name}»: ошибка",
                                    detail = module.lastError.orEmpty(),
                                    action = "integrations",
                                ))
                            } else if (module.oauthSupported && !module.authorized) {
                                add(ServerIssueDto(
                                    id = "integration:${module.id}",
                                    area = "integrations",
                                    severity = "warning",
                                    title = "«${module.name}»: требуется вход",
                                    detail = "Подключите аккаунт в разделе «Возможности → Интеграции»",
                                    action = "integrations",
                                ))
                            }
                        }
                        if (runtime.scheduler.isStopped()) {
                            add(ServerIssueDto(
                                id = "background",
                                area = "server",
                                severity = "warning",
                                title = "Фоновые задачи остановлены",
                                detail = "Напоминания и отложенные действия не выполняются",
                                action = "server",
                            ))
                        }
                        val battery = (diag["batteryLevel"] as? Int) ?: -1
                        if (battery in 0..14) {
                            add(ServerIssueDto(
                                id = "battery",
                                area = "display",
                                severity = "warning",
                                title = "Низкий заряд: $battery%",
                                detail = "Подключите питание, чтобы сервер не выключился",
                                action = "display",
                            ))
                        }
                    }
                    val health = when {
                        issues.any { it.severity == "error" } -> "error"
                        issues.isNotEmpty() -> "attention"
                        else -> "ok"
                    }
                    call.respond(ServerOverviewResponse(
                        version = runtime.version,
                        apiVersion = runtime.apiVersion,
                        health = health,
                        stateLabel = when (health) {
                            "error" -> "Требует внимания"
                            "attention" -> "Работает с замечаниями"
                            else -> "Сервер работает"
                        },
                        uptimeS = (System.currentTimeMillis() - runtime.startedAt) / 1000,
                        schemaVersion = runtime.store.schemaVersion(),
                        address = "${runtime.boundAddress}:8443",
                        tlsFingerprint = runtime.tlsFingerprint,
                        processRamMb = (diag["processRamMb"] as? Int) ?: 0,
                        ramUsedMb = (diag["ramUsedMb"] as? Int) ?: 0,
                        ramTotalMb = (diag["ramTotalMb"] as? Int) ?: 0,
                        batteryLevel = (diag["batteryLevel"] as? Int) ?: -1,
                        batteryTempC = (diag["batteryTempC"] as? Double) ?: -1.0,
                        thermal = diag["thermalStatus"]?.toString().orEmpty(),
                        queueDepth = (diag["queueDepth"] as? Int) ?: 0,
                        backgroundStopped = runtime.scheduler.isStopped(),
                        devicesConnected = (diag["devicesConnected"] as? Int) ?: 0,
                        connections = devices,
                        speech = mapOf(
                            "engine" to speech.ttsEngine,
                            "model" to speech.ttsModel,
                            "voice" to speech.voice,
                            "sampleRate" to runtime.speech.ttsGateway.currentConfig().sampleRate.toString(),
                            "ttsLoaded" to speech.ttsLoaded.toString(),
                            "asrLoaded" to speech.asrLoaded.toString(),
                            "speakerLoaded" to speech.speakerLoaded.toString(),
                            "vadLoaded" to speech.vadLoaded.toString(),
                            "error" to (speech.error ?: ""),
                        ),
                        llm = mapOf(
                            "provider" to llm["providerId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "model" to llm["model"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "mode" to llm["modeLabel"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "state" to llmState,
                            "lastError" to llm["lastError"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            "spendToday" to llm["spendToday"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        ),
                        wake = mapOf(
                            "enabled" to wakeEnabled.toString(),
                            "state" to wake.state.name,
                            "listening" to wake.listening.toString(),
                            "muted" to wake.muted.toString(),
                            "source" to runtime.settings.getString("wake_source"),
                            "lastPhrase" to wake.lastPhrase,
                            "lastScore" to wake.lastScore.toString(),
                            "lastError" to wake.lastError,
                            "triggers" to wake.triggers.toString(),
                            "errors" to wake.errors.toString(),
                            "lastLatencyMs" to wake.lastLatencyMs.toString(),
                        ),
                        issues = issues,
                        lastFailure = latestFailure(runtime),
                    ))
                }

                /** Live device stage; safe to poll from the panel and future clients. */
                get("/state") {
                    call.requireAdmin(runtime)
                    call.respond(runtime.serverState.value)
                }

                get("/logs") {
                    call.requireAdmin(runtime)
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                    val filter = call.request.queryParameters["q"].orEmpty()
                    call.respond(ServerLogsResponse(runtime.recentLogs(limit, filter)))
                }
            }

            route("/admin") {
                get("/devices") {
                    call.requireAdmin(runtime)
                    call.respond(runtime.store.listDevices())
                }
                post("/devices") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<AdminDeviceRequest>(16 * 1024)
                    val (device, token) = runtime.store.createDevice(body.name.take(64), body.ownerUserId, body.role)
                    runtime.events.publish("DeviceConnected", mapOf("deviceId" to device.deviceId), persistent = true)
                    call.respond(AdminDeviceResponse(device.deviceId, token))
                }
                post("/devices/{id}/revoke") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    if (id == runtime.localDeviceId()) throw ApiException(HttpStatusCode.Conflict, "cannot_revoke_local", "refusing to revoke the server device")
                    runtime.store.revokeDevice(id)
                    runtime.clientToolHub.cancelDevice(id)
                    runtime.deviceHub?.close(id, "device_revoked")
                    runtime.events.publish("DeviceRevoked", mapOf("deviceId" to id), persistent = true)
                    call.respond(toJson(mapOf("revoked" to true)))
                }
                get("/users") {
                    call.requireAdmin(runtime)
                    call.respond(runtime.store.listUsers())
                }
                post("/users") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<AdminUserRequest>(16 * 1024)
                    if (body.pin.length < 4) throw ApiException(HttpStatusCode.BadRequest, "weak_pin", "PIN must have at least 4 digits")
                    val ok = runtime.store.createUser(body.userId, body.displayName, body.role, body.pin, createdBy = p.userId)
                    if (!ok) throw ApiException(HttpStatusCode.Conflict, "user_exists", "user already exists")
                    call.respond(toJson(mapOf("created" to true)))
                }
                post("/users/{id}/status") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"]
                        ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    if (id == p.userId) throw ApiException(HttpStatusCode.Conflict, "cannot_block_self", "refusing to change own status")
                    val body = call.receiveLimitedJson<UserStatusRequest>(4 * 1024)
                    val status = body.status.takeIf { it in setOf("active", "blocked") }
                        ?: throw ApiException(HttpStatusCode.BadRequest, "bad_status", "status must be active or blocked")
                    if (!runtime.store.setUserStatus(id, status)) {
                        throw ApiException(HttpStatusCode.NotFound, "user_not_found", "user not found")
                    }
                    call.respond(toJson(mapOf("updated" to true, "status" to status)))
                }
                get("/metrics") {
                    call.requireAdmin(runtime)
                    call.respond(toJson(runtime.metrics.snapshot() + mapOf("diagnostics" to runtime.diagnostics())))
                }
                get("/audit") {
                    call.requireAdmin(runtime)
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 100
                    call.respond(toJson(runtime.store.listAudit(limit)))
                }
                get("/errors") {
                    call.requireAdmin(runtime)
                    call.respond(toJson(mapOf("errors" to runtime.log.errorMessages(), "logFile" to runtime.log.logFile().name)))
                }
                post("/wake/test") {
                    val p = call.requirePrincipal(runtime) ?: return@post
                    if (!runtime.requestLimiter.allow("wake-test:${p.deviceId}")) {
                        throw ApiException(HttpStatusCode.TooManyRequests, "rate_limit", "too many wake tests")
                    }
                    call.requireReplay(runtime, p)
                    if (!runtime.speech.isReady()) {
                        throw ApiException(HttpStatusCode.ServiceUnavailable, "speech_unavailable", "speech models are not loaded")
                    }
                    val bytes = call.receiveBytesLimited(15 * 1024 * 1024)
                    if (bytes.size < 1000) throw ApiException(HttpStatusCode.BadRequest, "audio_too_short", "WAV is empty")
                    val started = System.nanoTime()
                    val vr = runtime.speech.transcribeWav(bytes)
                    val match = dev.afina.core.wake.WakeMatcher { runtime.settings.wakePhrases() }
                        .match(vr.transcript, runtime.settings.getFloat("wake_phrase_threshold"))
                    val identity = vr.identity
                    call.respond(toJson(mapOf(
                        "transcript" to vr.transcript,
                        "matched" to match.matched,
                        "phrase" to match.phrase,
                        "score" to match.score,
                        "command" to match.command,
                        "identityStatus" to identity.status.name,
                        "userId" to identity.userId,
                        "identityScore" to identity.bestScore,
                        "identityMargin" to identity.margin,
                        "speechMs" to vr.speechMs,
                        "timings" to vr.timings,
                        "totalMs" to (System.nanoTime() - started) / 1e6,
                        "strictVoice" to runtime.settings.getBool("wake_strict_voice"),
                    )))
                }
                post("/wake/config") {
                    val p = call.requirePrincipal(runtime) ?: return@post
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<kotlinx.serialization.json.JsonObject>(16 * 1024)
                    var changed = 0
                    var enabledChanged = false
                    var muteChanged = false
                    for ((key, value) in body) {
                        if (!key.startsWith("wake_")) continue
                        val text = value.jsonPrimitive.contentOrNull ?: continue
                        runtime.settings.set(key, text)
                        changed++
                        if (key == "wake_enabled") enabledChanged = true
                        if (key == "wake_mute") muteChanged = true
                    }
                    val ctx = runtime.context
                    runCatching {
                        val svc = android.content.Intent(ctx, dev.afina.core.app.AssistantService::class.java)
                        when {
                            enabledChanged && runtime.settings.getBool("wake_enabled") -> {
                                svc.action = dev.afina.core.app.AssistantService.ACTION_WAKE_START
                                androidx.core.content.ContextCompat.startForegroundService(ctx, svc)
                            }
                            enabledChanged -> {
                                svc.action = dev.afina.core.app.AssistantService.ACTION_WAKE_STOP
                                ctx.startService(svc)
                            }
                            muteChanged -> {
                                svc.action = dev.afina.core.app.AssistantService.ACTION_WAKE_REFRESH
                                ctx.startService(svc)
                            }
                            else -> Unit
                        }
                    }
                    call.respond(toJson(mapOf(
                        "changed" to changed,
                        "values" to runtime.settings.group(dev.afina.core.storage.SettingGroup.WAKE)
                            .associate { it.key to runtime.settings.label(it) },
                    )))
                }
                get("/wake/status") {
                    val p = call.requirePrincipal(runtime) ?: return@get
                    val s = runtime.wakeState.value
                    call.respond(toJson(mapOf(
                        "state" to s.state.name,
                        "listening" to s.listening,
                        "muted" to s.muted,
                        "triggers" to s.triggers,
                        "phraseRejects" to s.phraseRejects,
                        "voiceRejects" to s.voiceRejects,
                        "errors" to s.errors,
                        "lastPhrase" to s.lastPhrase,
                        "lastScore" to s.lastScore,
                        "lastIdentity" to s.lastIdentity,
                        "lastIdentityScore" to s.lastIdentityScore,
                        "lastIdentityMargin" to s.lastIdentityMargin,
                        "lastError" to s.lastError,
                        "lastLatencyMs" to s.lastLatencyMs,
                        "strictVoice" to runtime.settings.getBool("wake_strict_voice"),
                        "enabled" to runtime.settings.getBool("wake_enabled"),
                    )))
                }
                post("/wake/play") {
                    val p = call.requirePrincipal(runtime) ?: return@post
                    call.requireReplay(runtime, p)
                    val bytes = call.receiveBytesLimited(15 * 1024 * 1024)
                    if (bytes.size < 1000) throw ApiException(HttpStatusCode.BadRequest, "audio_too_short", "WAV is empty")
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        dev.afina.core.ui.playWavBlocking(bytes)
                    }
                    call.respond(toJson(mapOf("played" to bytes.size)))
                }
                post("/display/config") {
                    val p = call.requirePrincipal(runtime) ?: return@post
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<kotlinx.serialization.json.JsonObject>(16 * 1024)
                    val prefixes = listOf("oled_", "brightness_", "night_", "idle_", "poll_", "pixel_", "weather_", "screen_")
                    var changed = 0
                    for ((key, value) in body) {
                        if (prefixes.none { key.startsWith(it) }) continue
                        val text = value.jsonPrimitive.contentOrNull ?: continue
                        runtime.settings.set(key, text)
                        changed++
                    }
                    call.respond(toJson(mapOf(
                        "changed" to changed,
                        "values" to runtime.settings.all()
                            .filter { d -> prefixes.any { d.key.startsWith(it) } }
                            .associate { it.key to runtime.settings.label(it) },
                    )))
                }
                get("/llm/config") {
                    call.requireAdmin(runtime)
                    call.respond(runtime.llm.publicConfig())
                }
                put("/llm/config") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val incoming = call.receiveLimitedJson<dev.afina.core.llm.LlmConfig>(64 * 1024)
                    val old = runtime.llm.currentConfig()
                    val merged = incoming.copy(providers = incoming.providers.map { np ->
                        val prev = old.providers.firstOrNull { it.id == np.id }
                        val sameEndpoint = prev != null && prev.baseUrl.trimEnd('/') == np.baseUrl.trimEnd('/')
                        np.copy(
                            apiKey = if (np.apiKey.isBlank() && sameEndpoint) prev?.apiKey.orEmpty() else np.apiKey,
                            apiKey2 = if (np.apiKey2.isBlank() && sameEndpoint) prev?.apiKey2.orEmpty() else np.apiKey2,
                            requiresApiKey = np.requiresApiKey && (prev?.requiresApiKey ?: true),
                        )
                    })
                    runtime.llm.updateConfig(merged)
                    call.respond(runtime.llm.publicConfig())
                }
                get("/llm/templates") {
                    call.requireAdmin(runtime)
                    call.respond(toJson(dev.afina.core.llm.ProviderTemplates.all()))
                }
                get("/llm/profiles/{id}/models") {
                    call.requireAdmin(runtime)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    try {
                        call.respond(toJson(mapOf("models" to runtime.llm.listModels(id))))
                    } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadGateway, "models_unavailable", (e.message ?: "models failed").take(300))
                    }
                }
                post("/llm/profiles/{id}/test") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    val body = try { call.receiveLimitedJson<LlmTestRequest>(16 * 1024) } catch (_: Throwable) { LlmTestRequest() }
                    call.respond(toJson(runtime.llm.testProfile(id, body.prompt, body.stream)))
                }
                get("/llm/profiles/{id}/usage") {
                    call.requireAdmin(runtime)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    try { call.respond(runtime.llm.providerUsage(id)) }
                    catch (e: Throwable) { throw ApiException(HttpStatusCode.BadGateway, "usage_unavailable", (e.message ?: "usage failed").take(300)) }
                }
                post("/llm/profiles") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val profile = call.receiveLimitedJson<dev.afina.core.llm.LlmProviderConfig>(32 * 1024)
                    try { runtime.llm.addProfile(profile) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_profile", (e.message ?: "bad profile").take(300))
                    }
                    call.respond(runtime.llm.publicConfig())
                }
                put("/llm/profiles/{id}") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    val profile = call.receiveLimitedJson<dev.afina.core.llm.LlmProviderConfig>(32 * 1024)
                    try { runtime.llm.updateProfile(id, profile) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_profile", (e.message ?: "bad profile").take(300))
                    }
                    call.respond(runtime.llm.publicConfig())
                }
                post("/llm/profiles/{id}/duplicate") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    try { runtime.llm.duplicateProfile(id) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_profile", (e.message ?: "duplicate failed").take(300))
                    }
                    call.respond(runtime.llm.publicConfig())
                }
                delete("/llm/profiles/{id}") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    try { runtime.llm.deleteProfile(id) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_profile", (e.message ?: "delete failed").take(300))
                    }
                    call.respond(runtime.llm.publicConfig())
                }
                post("/llm/select") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<ProfileSelectRequest>(8 * 1024)
                    if (body.profileId.isNullOrBlank()) throw ApiException(HttpStatusCode.BadRequest, "profile_required", "profileId required")
                    try { runtime.llm.selectDefault(body.profileId) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_profile", (e.message ?: "select failed").take(300))
                    }
                    call.respond(runtime.llm.publicConfig())
                }
                post("/llm/fallback") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<ProfileSelectRequest>(8 * 1024)
                    runtime.llm.selectFallback(body.profileId)
                    call.respond(runtime.llm.publicConfig())
                }
                post("/llm/tasks/{task}") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val task = call.parameters["task"] ?: throw ApiException(HttpStatusCode.BadRequest, "task_required", "task required")
                    if (task !in setOf("dialog", "intent", "agent", "reasoning", "memory", "conflict", "profile", "consolidation", "research", "self_analysis", "default")) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_task", "unknown task category")
                    }
                    val body = call.receiveLimitedJson<TaskProfileRequest>(8 * 1024)
                    runtime.llm.assignTask(task, body.profileId)
                    call.respond(runtime.llm.publicConfig())
                }
                post("/llm/test") {
                    call.requireAdmin(runtime)
                    val body = call.receiveLimitedJson<LlmTestRequest>(16 * 1024)
                    val response = runtime.llm.complete(
                        listOf(dev.afina.core.llm.LlmMessage("user", body.prompt)),
                        "llm-test-" + UUID.randomUUID(),
                        category = "probe", profileOverride = body.profileId,
                    )
                    call.respond(toJson(mapOf("text" to response.text, "provider" to response.providerId, "model" to response.model)))
                }
                get("/web/config") {
                    call.requireAdmin(runtime)
                    call.respond(runtime.web.publicConfig())
                }
                put("/web/config") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<dev.afina.core.web.WebConfig>(64 * 1024)
                    try { runtime.web.updateConfig(body) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_web_config", (e.message ?: "bad config").take(300))
                    }
                    call.respond(runtime.web.publicConfig())
                }
                post("/web/profiles") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<dev.afina.core.web.SearchProviderConfig>(32 * 1024)
                    try { runtime.web.addProfile(body) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_search_profile", (e.message ?: "bad profile").take(300))
                    }
                    call.respond(runtime.web.publicConfig())
                }
                put("/web/profiles/{id}") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    val body = call.receiveLimitedJson<dev.afina.core.web.SearchProviderConfig>(32 * 1024)
                    try { runtime.web.updateProfile(id, body) } catch (e: Throwable) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_search_profile", (e.message ?: "bad profile").take(300))
                    }
                    call.respond(runtime.web.publicConfig())
                }
                delete("/web/profiles/{id}") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    runtime.web.deleteProfile(id)
                    call.respond(runtime.web.publicConfig())
                }
                post("/web/select") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<ProfileSelectRequest>(8 * 1024)
                    runtime.web.selectDefault(body.profileId)
                    call.respond(runtime.web.publicConfig())
                }
                post("/web/fallback") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<ProfileSelectRequest>(8 * 1024)
                    runtime.web.selectFallback(body.profileId)
                    call.respond(runtime.web.publicConfig())
                }
                post("/web/profiles/{id}/test") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val id = call.parameters["id"] ?: throw ApiException(HttpStatusCode.BadRequest, "id_required", "id required")
                    call.respond(toJson(runtime.web.testProfile(id)))
                }
                post("/backup") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<BackupPasswordRequest>(16 * 1024)
                    val result = runtime.memoryBackup.exportSystem(p.userId ?: p.deviceId, body.password)
                    call.respond(BackupArchiveResponse(
                        runtime.memoryBackup.encodeForApi(result), result.sha256, result.counts,
                    ))
                }
                post("/restore") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val body = call.receiveLimitedJson<BackupImportRequest>(64 * 1024 * 1024 / 2)
                    val counts = try {
                        runtime.memoryBackup.importSystem(p.userId ?: p.deviceId,
                            runtime.memoryBackup.decodeFromApi(body.dataBase64), body.password)
                    } catch (e: Exception) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_backup", "archive is corrupt or password is wrong")
                    }
                    call.respond(RestoreResponse(counts))
                }
                post("/stop") {
                    val p = call.requireAdmin(runtime)
                    call.requireReplay(runtime, p)
                    val n = runtime.scheduler.emergencyStop()
                    runtime.speech.stopTts()
                    call.respond(toJson(mapOf("stopped" to true, "cancelledTasks" to n)))
                }
                post("/resume") {
                    val p = call.requireAdmin(runtime)
                    call.requireReplay(runtime, p)
                    runtime.scheduler.resume()
                    call.respond(toJson(mapOf("resumed" to true)))
                }
                post("/speaker/enroll") {
                    val p = call.requirePrincipal(runtime) ?: return@post
                    val target = call.request.queryParameters["userId"] ?: p.userId
                        ?: throw ApiException(HttpStatusCode.BadRequest, "user_required", "userId required")
                    val allowed = (p.userId == target && p.authLevel in setOf(AuthLevel.USER, AuthLevel.STRONG)) ||
                        (p.role == Role.ADMIN && p.authLevel == AuthLevel.STRONG)
                    if (!allowed) throw ApiException(HttpStatusCode.Forbidden, "permission_denied", "cannot enroll another user")
                    if (runtime.store.getUser(target) == null) throw ApiException(HttpStatusCode.NotFound, "unknown_user", "user not found")
                    if (!runtime.speech.isReady()) throw ApiException(HttpStatusCode.ServiceUnavailable, "speech_unavailable", "speech models not loaded")
                    val bytes = call.receiveBytesLimited(10 * 1024 * 1024)
                    val counts = runtime.speech.enroll(target, bytes)
                    call.respond(EnrollResponse(target, counts))
                }
                post("/speaker/identify") {
                    call.requireAdmin(runtime)
                    if (!runtime.speech.isReady()) throw ApiException(HttpStatusCode.ServiceUnavailable, "speech_unavailable", "speech models are not loaded")
                    val bytes = call.receiveBytesLimited(10 * 1024 * 1024)
                    call.respond(IdentityResponse(runtime.speech.identifyWav(bytes)))
                }
                get("/speaker/templates") {
                    val p = call.requirePrincipal(runtime) ?: return@get
                    val target = call.request.queryParameters["userId"] ?: p.userId
                        ?: throw ApiException(HttpStatusCode.BadRequest, "user_required", "userId required")
                    if (p.userId != target && !(p.role == Role.ADMIN && p.authLevel in setOf(AuthLevel.USER, AuthLevel.STRONG))) {
                        throw ApiException(HttpStatusCode.Forbidden, "permission_denied", "cannot inspect another user")
                    }
                    val counts = runtime.store.speakerTemplates(target).groupingBy { it.second }.eachCount()
                    call.respond(toJson(mapOf("userId" to target, "models" to counts)))
                }
                get("/speaker/current") {
                    call.requirePrincipal(runtime) ?: return@get
                    val token = runtime.userToken()
                    val current = token?.let { runtime.auth.authenticate(it) }
                    val userId = current?.userId
                    if (userId == null) {
                        call.respond(toJson(mapOf(
                            "userId" to null,
                            "models" to emptyMap<String, Int>(),
                            "hint" to "no logged-in user",
                        )))
                        return@get
                    }
                    val counts = runtime.store.speakerTemplates(userId).groupingBy { it.second }.eachCount()
                    call.respond(toJson(mapOf("userId" to userId, "models" to counts)))
                }
                delete("/speaker/current") {
                    call.requirePrincipal(runtime) ?: return@delete
                    val token = runtime.userToken()
                    val current = token?.let { runtime.auth.authenticate(it) }
                    val userId = current?.userId
                        ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "no logged-in user")
                    runtime.store.deleteSpeakerTemplates(userId)
                    call.respond(toJson(mapOf("deleted" to true, "userId" to userId)))
                }
                delete("/speaker/self") {
                    val p = call.requirePrincipal(runtime) ?: return@delete
                    val userId = p.userId
                        ?: throw ApiException(HttpStatusCode.Forbidden, "user_required", "user token required")
                    runtime.store.deleteSpeakerTemplates(userId)
                    call.respond(toJson(mapOf("deleted" to true, "userId" to userId)))
                }
                delete("/speaker/templates/{userId}") {
                    val p = call.requireAdminStrong(runtime)
                    call.requireReplay(runtime, p)
                    val target = call.parameters["userId"] ?: throw ApiException(HttpStatusCode.BadRequest, "user_required", "userId required")
                    runtime.store.deleteSpeakerTemplates(target)
                    runtime.events.publish("SpeakerTemplateDeleted", mapOf("userId" to target), persistent = true)
                    call.respond(toJson(mapOf("deleted" to true, "userId" to target)))
                }
                post("/tts") {
                    call.requireAdmin(runtime)
                    if (!runtime.speech.status().ttsLoaded) throw ApiException(HttpStatusCode.ServiceUnavailable, "tts_unavailable", "TTS is not loaded")
                    val body = call.receiveLimitedJson<TtsTestRequest>(16 * 1024)
                    if (body.text.isBlank() || body.text.length > 2000) throw ApiException(HttpStatusCode.BadRequest, "bad_text", "text must be 1..2000 chars")
                    val sampleEngine = body.engine?.takeIf { it.isNotBlank() }
                        ?: runtime.speech.ttsGateway.currentEngine().ifBlank { "silero" }
                    val chunk = runtime.speech.ttsGateway.sample(
                        body.text, sampleEngine, body.voice,
                        body.speed ?: 1f, body.sampleRate,
                    )
                    call.response.headers.append("X-TTS-Engine", chunk.engine)
                    call.response.headers.append("X-TTS-Voice", chunk.voice)
                    call.response.headers.append("X-TTS-Sample-Rate", chunk.sampleRate.toString())
                    call.respondBytes(chunk.wav, ContentType.parse("audio/wav"))
                }
                get("/routing/eval") {
                    call.requireAdmin(runtime)
                    val split = call.request.queryParameters["split"] ?: "test"
                    call.respond(runtime.evaluateRouting(split))
                }
                get("/policy") {
                    call.requireAdmin(runtime)
                    call.respond(toJson(mapOf(
                        "default" to "deny",
                        "roles" to listOf("ADMIN", "USER", "GUEST", "SYSTEM"),
                        "authLevels" to listOf("NONE", "DEVICE", "VOICE", "USER", "STRONG"),
                        "rules" to mapOf(
                            "personalMemory" to "owner only; admin has no content access",
                            "familyMemory" to "registered USER; voice write requires confirmation",
                            "voicePersonal" to "always requires authorized-client confirmation",
                            "admin" to "ADMIN role + USER/STRONG token",
                            "critical" to "STRONG token or confirmation",
                        ),
                    )))
                }
                get("/diagnostics") {
                    call.requireAdmin(runtime)
                    call.respond(toJson(runtime.diagnostics()))
                }
                get("/network/diagnostics") {
                    call.requireAdmin(runtime)
                    val deep = call.request.queryParameters["deep"]?.toBooleanStrictOrNull() ?: false
                    call.respond(toJson(runtime.networkDiagnostics(deep)))
                }
                post("/llm/reasoning-probe") {
                    call.requireAdmin(runtime)
                    call.respond(toJson(runtime.llm.reasoningProbe()))
                }
                post("/memory/reindex") {
                    call.requireAdmin(runtime)
                    var count = 0
                    for (u in runtime.store.listUsers()) {
                        runtime.memoryRetrieval.indexAll(u.userId, "personal")
                        count += runtime.memoryRepository.listItems("personal", u.userId,
                            setOf(MemoryStatus.ACTIVE), 100_000).size
                    }
                    runtime.memoryRetrieval.indexAll("", "family")
                    runtime.memoryRetrieval.indexAll("", "assistant")
                    call.respond(toJson(mapOf("indexed" to count, "model" to runtime.embeddingModel.id)))
                }
                post("/embeddings/model") {
                    val p = call.requireAdminStrong(runtime)
                    val body = call.receiveLimitedJson<EmbeddingModelRequest>(8 * 1024)
                    if (body.model !in setOf("rubert-tiny", "rubert-tiny2", "hash-ngram-384")) {
                        throw ApiException(HttpStatusCode.BadRequest, "bad_model", "unknown model")
                    }
                    runtime.store.setSetting("embedding_model", body.model)
                    call.respond(toJson(mapOf("model" to body.model, "restartRequired" to true)))
                }
            }

            webSocket("/ws/device") {
                val principal = call.wsPrincipal(runtime)
                if (principal == null) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
                    return@webSocket
                }
                val hub = runtime.deviceHub
                if (hub == null) {
                    close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "server not ready"))
                    return@webSocket
                }
                hub.attach(principal.deviceId, this, admin = principal.role == Role.ADMIN && principal.userId != null)
                try {
                    send(Frame.Text(appJson.encodeToString(JsonObject.serializer(), buildJsonObject {
                        put("type", "hello"); put("deviceId", principal.deviceId); put("version", runtime.version)
                        put("apiVersion", runtime.apiVersion)
                        put("admin", principal.role == Role.ADMIN && principal.userId != null)
                    })))
                    if (principal.role == Role.ADMIN && principal.userId != null) {
                        send(Frame.Text(appJson.encodeToString(JsonObject.serializer(), buildJsonObject {
                            put("type", "server_state")
                            put("state", appJson.encodeToJsonElement(ServerState.serializer(), runtime.serverState.value))
                        })))
                    }
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val obj = try { appJson.parseToJsonElement(frame.readText()).jsonObject } catch (_: Throwable) { continue }
                        when (obj["type"]?.jsonPrimitive?.content) {
                            "ping" -> send(Frame.Text("""{"type":"pong"}"""))
                            "ack" -> {
                                val id = obj["actionId"]?.jsonPrimitive?.content
                                val success = obj["success"]?.jsonPrimitive?.booleanOrNull ?: false
                                if (id != null) hub.acknowledge(id, success)
                            }
                            else -> send(Frame.Text("""{"type":"error","code":"unknown_message"}"""))
                        }
                    }
                } finally {
                    hub.detach(principal.deviceId, this)
                }
            }

            webSocket("/ws/stream") {
                val principal = call.wsPrincipal(runtime)
                if (principal == null) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
                    return@webSocket
                }
                if (!runtime.speech.status().streamingAsrLoaded) {
                    close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "streaming_asr_unavailable"))
                    return@webSocket
                }
                var session: dev.afina.core.speech.StreamingSession? = null
                var samples = 0
                try {
                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Text -> {
                                val obj = try { appJson.parseToJsonElement(frame.readText()).jsonObject } catch (_: Throwable) { continue }
                                when (obj["type"]?.jsonPrimitive?.content) {
                                    "start" -> {
                                        session = runtime.speech.streamStart()
                                        samples = 0
                                        send(Frame.Text("""{"type":"started"}"""))
                                    }
                                    "end" -> {
                                        val s = session
                                        if (s == null) {
                                            send(Frame.Text("""{"type":"error","code":"not_started"}"""))
                                        } else {
                                            val vr = s.finish()
                                            session = null
                                            val result = handleStreamingFinal(runtime, principal, vr)
                                            send(Frame.Text(appJson.encodeToString(CoreResult.serializer(), result)))
                                        }
                                    }
                                    "cancel" -> {
                                        session?.cancel(); session = null
                                        send(Frame.Text("""{"type":"cancelled"}"""))
                                    }
                                }
                            }
                            is Frame.Binary -> {
                                val s = session ?: continue
                                val pcm = pcm16ToFloat(frame.data)
                                samples += pcm.size
                                if (samples > 16000 * 60) {
                                    send(Frame.Text("""{"type":"error","code":"audio_too_long"}"""))
                                    s.cancel(); session = null
                                    continue
                                }
                                val partial = s.feed(pcm, 16000)
                                if (partial.isNotBlank()) {
                                    send(Frame.Text(appJson.encodeToString(JsonObject.serializer(), buildJsonObject {
                                        put("type", "partial"); put("text", partial)
                                    })))
                                }
                            }
                            else -> {}
                        }
                    }
                } finally {
                    session?.cancel()
                }
            }
        }
    }
}

private suspend fun handleStreamingFinal(
    runtime: AssistantRuntime,
    principal: AuthenticatedPrincipal,
    vr: dev.afina.core.speech.VoiceResult,
): CoreResult {
    val requestId = UUID.randomUUID().toString()
    val userId = if (vr.identity.status == IdentityStatus.RECOGNIZED) vr.identity.userId else null
    val authLevel = if (userId != null) AuthLevel.VOICE else AuthLevel.DEVICE
    val session = runtime.store.createSession(principal.deviceId, userId, vr.identity.status, authLevel)
    val request = CoreRequest(
        requestId = requestId, correlationId = requestId, sessionId = session.sessionId,
        deviceId = principal.deviceId, principal = principal, speakerIdentity = vr.identity,
        authenticationLevel = authLevel, effectiveUserId = userId, inputType = InputType.AUDIO,
        content = vr.transcript, timestamp = System.currentTimeMillis(), locale = "ru-RU",
        timezone = runtime.zone().id, origin = "ws_stream", capabilities = emptySet(),
        executionDeadline = System.currentTimeMillis() + 45_000,
    )
    return runtime.orchestrator.handle(request, wantAudio = true).copy(
        metrics = vr.timings + ("speechMs" to vr.speechMs),
    )
}

private fun pcm16ToFloat(bytes: ByteArray): FloatArray {
    val n = bytes.size / 2
    val out = FloatArray(n)
    val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until n) out[i] = bb.short.toInt() / 32768f
    return out
}

private suspend fun ApplicationCall.requireReplay(runtime: AssistantRuntime, principal: AuthenticatedPrincipal) {
    val requestId = request.headers["X-Request-Id"]
        ?: throw ApiException(HttpStatusCode.BadRequest, "replay_protection", "X-Request-Id is required")
    val nonce = request.headers["X-Nonce"]
        ?: throw ApiException(HttpStatusCode.BadRequest, "replay_protection", "X-Nonce is required")
    val timestamp = request.headers["X-Timestamp"]?.toLongOrNull()
        ?: throw ApiException(HttpStatusCode.BadRequest, "replay_protection", "X-Timestamp is required")
    when (val result = runtime.replayGuard.check(principal.deviceId, requestId, nonce, timestamp)) {
        is ReplayGuard.Result.Ok -> Unit
        is ReplayGuard.Result.Rejected -> throw ApiException(HttpStatusCode.Conflict, result.code, result.message)
    }
}

private suspend fun ApplicationCall.requirePrincipal(runtime: AssistantRuntime): AuthenticatedPrincipal? {
    val token = bearerToken()
    if (token == null) {
        respond(HttpStatusCode.Unauthorized, ApiErrorBody(CoreError("unauthorized", "missing bearer token")))
        return null
    }
    val principal = runtime.auth.authenticate(token)
    if (principal == null) {
        respond(HttpStatusCode.Unauthorized, ApiErrorBody(CoreError("unauthorized", "invalid or revoked token")))
        return null
    }
    return principal
}

private suspend fun ApplicationCall.requireAdmin(runtime: AssistantRuntime): AuthenticatedPrincipal {
    val p = requirePrincipal(runtime) ?: throw ApiException(HttpStatusCode.Unauthorized, "unauthorized", "authentication required")
    if (!runtime.auth.requireAdmin(p)) throw ApiException(HttpStatusCode.Forbidden, "admin_required", "administrator role and user token required")
    return p
}

private suspend fun ApplicationCall.requireAdminStrong(runtime: AssistantRuntime): AuthenticatedPrincipal {
    val p = requireAdmin(runtime)
    if (p.authLevel != AuthLevel.STRONG) throw ApiException(HttpStatusCode.Forbidden, "step_up_required", "STRONG token required; call /v1/auth/stepup")
    return p
}

private fun ApplicationCall.bearerToken(): String? {
    val h = request.headers["Authorization"] ?: return null
    if (!h.startsWith("Bearer ")) return null
    return h.removePrefix("Bearer ").trim().takeIf { it.isNotBlank() }
}

private fun llmStateLabel(state: String): String = when (state) {
    "available" -> "готова"
    "unavailable" -> "нет связи"
    "quota_exceeded" -> "лимит исчерпан"
    "not_configured" -> "не настроена"
    "offline" -> "офлайн"
    "test" -> "тестовый режим"
    else -> "не проверена"
}

private fun latestFailure(runtime: AssistantRuntime): ServerFailureDto? {
    val file = runtime.log.errorLogFile()
    if (!file.isFile) return null
    val line = runCatching {
        file.readLines(Charsets.UTF_8).lastOrNull { it.isNotBlank() }
    }.getOrNull() ?: return null
    val obj = runCatching { appJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
    val event = obj["event"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val at = obj["ts"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val ageMs = runCatching {
        System.currentTimeMillis() - java.time.Instant.parse(at).toEpochMilli()
    }.getOrDefault(0L)
    if (ageMs > 24L * 60 * 60 * 1000) return null
    return ServerFailureDto(
        at = at,
        event = event,
        message = obj["error"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        requestId = obj["requestId"]?.jsonPrimitive?.contentOrNull,
        action = failureAction(event),
    )
}

private fun failureAction(event: String): String = when {
    event.startsWith("wake") -> "wake"
    event.contains("speech") || event.contains("tts") || event.contains("asr") -> "speech"
    event.contains("llm") -> "llm"
    event.contains("oauth") || event.contains("gmail") || event.contains("integration") -> "integrations"
    event.contains("http") -> "diagnostics"
    else -> "diagnostics"
}

private fun oauthHtml(ok: Boolean, message: String): String {
    val color = if (ok) "#4FBF8C" else "#D97A6E"
    val safe = message
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
    return """<!doctype html><html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Companion OAuth</title></head>
<body style="background:#000;color:#C8D6CD;font-family:system-ui,sans-serif;padding:40px 24px">
<h2 style="color:$color">${if (ok) "Готово" else "Ошибка"}</h2>
<p>$safe</p>
<p style="color:#8FA69B">Вернитесь в приложение Companion.</p>
</body></html>"""
}

private fun ApplicationCall.wsPrincipal(runtime: AssistantRuntime): AuthenticatedPrincipal? {
    val token = bearerToken() ?: return null
    return runtime.auth.authenticate(token)
}

private fun ApplicationCall.sessionFor(
    runtime: AssistantRuntime,
    principal: AuthenticatedPrincipal,
    provided: String?,
    status: IdentityStatus,
    authLevel: AuthLevel,
    userId: String?,
    create: Boolean,
): String? {
    if (provided != null) {
        val session = runtime.store.getSession(provided, principal.deviceId)
            ?: throw ApiException(HttpStatusCode.Forbidden, "session_mismatch", "session is missing, expired or belongs to another device")
        if (principal.userId != null && session.userId != null && session.userId != principal.userId) {
            throw ApiException(HttpStatusCode.Forbidden, "session_mismatch", "session belongs to another user")
        }
        if (userId != null && session.userId != null && session.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "session_mismatch", "session belongs to another speaker")
        }
        runtime.store.touchSession(provided)
        return provided
    }
    if (!create) return null
    return runtime.store.createSession(principal.deviceId, userId, status, authLevel).sessionId
}

private fun memoryDecision(
    runtime: AssistantRuntime,
    p: AuthenticatedPrincipal,
    space: String,
    op: Operation,
    risk: Risk,
): PermissionDecision? {
    val type = when (space) {
        "personal" -> "personal_memory"
        "family" -> "family_memory"
        "assistant" -> "assistant_memory"
        else -> return null
    }
    val owner = if (space == "personal") p.userId else null
    return runtime.permissions.check(p, null, op, ResourceRef(type, ownerUserId = owner, risk = risk))
}

private suspend inline fun <reified T : Any> ApplicationCall.receiveLimitedJson(maxBytes: Int): T {
    val declared = request.contentLength() ?: 0
    if (declared > maxBytes) throw ApiException(HttpStatusCode.PayloadTooLarge, "body_too_large", "request body is too large")
    return try { receive<T>() } catch (e: Throwable) {
        throw ApiException(HttpStatusCode.BadRequest, "bad_json", e.message ?: "invalid JSON")
    }
}

private suspend fun ApplicationCall.receiveBytesLimited(maxBytes: Int): ByteArray {
    val declared = request.contentLength() ?: 0
    if (declared > maxBytes) throw ApiException(HttpStatusCode.PayloadTooLarge, "body_too_large", "request body is too large")
    val channel = receiveChannel()
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val n = channel.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n > 0) {
            total += n
            if (total > maxBytes) throw ApiException(HttpStatusCode.PayloadTooLarge, "body_too_large", "request body is too large")
            out.write(buf, 0, n)
        }
        if (n == 0 && channel.isClosedForRead) break
    }
    return out.toByteArray()
}

private fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Map<*, *> -> buildJsonObject { for ((k, v) in value) put(k.toString(), toJson(v)) }
    is Iterable<*> -> buildJsonArray { for (v in value) add(toJson(v)) }
    is Array<*> -> buildJsonArray { for (v in value) add(toJson(v)) }
    else -> JsonPrimitive(value.toString())
}

private fun toolLabel(name: String): String = when (name) {
    "Web search" -> "поиск в интернете"
    "Read web page" -> "чтение источника"
    "Search memory" -> "поиск в памяти"
    "Propose memory" -> "запись в память"
    "Current time" -> "текущее время"
    "Current date" -> "текущая дата"
    "Calculator" -> "калькулятор"
    "Shopping list" -> "список покупок"
    "Schedule reminder" -> "напоминание"
    "Device status" -> "диагностика"
    "Device control" -> "управление устройством"
    else -> name
}
