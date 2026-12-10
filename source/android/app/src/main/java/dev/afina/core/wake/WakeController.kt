package dev.afina.core.wake

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.afina.core.StreamingVadSession
import dev.afina.core.WavReader
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.IdentityStatus
import dev.afina.core.model.InputType
import dev.afina.core.model.ServerStage
import dev.afina.core.model.SpeakerIdentity
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.ui.playWavBlocking
import dev.afina.core.wavBytes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * Desk wake-word controller: AudioRecord + Silero VAD + GigaAM CTC + matcher +
 * speaker identity + the existing orchestrator. It is intentionally a single
 * state machine: while the assistant thinks or speaks, microphone frames are
 * discarded (half-duplex), then the controller listens for a follow-up.
 *
 * Privacy: segment audio is kept only in RAM. Segments without a phrase are not
 * logged and not persisted; only counters are updated.
 */
class WakeController(
    private val context: Context,
    private val runtime: AssistantRuntime,
) {
    private val settings = runtime.settings
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val matcher = WakeMatcher { settings.wakePhrases() }
    private val ring = RingBuffer(16_000 * 10)

    @Volatile private var running = false
    @Volatile private var manualListen = false
    @Volatile private var manualUntil = 0L
    @Volatile private var lastMicUpdate = 0L
    @Volatile private var paused = false
    @Volatile private var muted = false
    @Volatile private var processing = false
    @Volatile private var state = WakeState.OFF
    private var record: AudioRecord? = null
    private var vad: StreamingVadSession? = null
    private var followUpUntil = 0L
    private var phraseAudio: FloatArray? = null
    private var pinPrincipal: AuthenticatedPrincipal? = null
    private var triggers = 0L
    private var phraseRejects = 0L
    private var voiceRejects = 0L
    private var errors = 0L
    private var lastPhrase = ""
    private var lastScore = 0f
    private var lastIdentity = ""
    private var lastIdentityScore = -99f
    private var lastIdentityMargin = 0f
    private var lastError = ""
    private var lastLatencyMs = 0.0
    private var segmentEndedAt = 0L

    fun isRunning(): Boolean = running
    fun currentState(): WakeState = state

    fun start(): Boolean {
        if (running) return true
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            fail("record_permission_denied")
            return false
        }
        muted = settings.getBool("wake_mute")
        if (muted) {
            running = true
            setState(WakeState.MUTED)
            return true
        }
        val session = StreamingVadSession(
            context = context,
            threshold = settings.getFloat("wake_sensitivity"),
            minSilence = 0.35f,
            minSpeech = 0.25f,
            maxSpeech = settings.getInt("wake_max_segment_ms") / 1000f,
        )
        val loadMs = try {
            session.load()
        } catch (e: Throwable) {
            fail("vad_load_failed: ${e.message}", e)
            return false
        }
        vad = session
        if (!openRecord()) {
            session.release()
            vad = null
            return false
        }
        running = true
        paused = false
        setState(WakeState.LISTENING)
        runtime.manualListenHandler = { triggerManualListen() }
        runtime.log.info("wake_started", mapOf(
            "source" to settings.getEnum("wake_source"),
            "vadLoadMs" to loadMs,
            "phrases" to settings.wakePhrases().size,
            "strict" to settings.getBool("wake_strict_voice"),
        ))
        return true
    }

    fun stop() {
        running = false
        paused = false
        processing = false
        manualListen = false
        runtime.manualListenHandler = null
        closeRecord()
        vad?.release()
        vad = null
        ring.clear()
        phraseAudio = null
        setState(WakeState.OFF)
    }

    fun release() {
        stop()
        scope.cancel()
    }

    /** Re-reads wake_mute; called from settings UI and the notification action. */
    fun refreshMute() {
        val next = settings.getBool("wake_mute")
        if (next == muted) return
        muted = next
        if (!running) return
        if (muted) {
            paused = true
            closeRecord()
            setState(WakeState.MUTED)
        } else {
            if (openRecord()) {
                paused = false
                setState(WakeState.LISTENING)
            }
        }
    }

    /**
     * Short tap on the dashboard scene: wait for the next speech segment and
     * treat it as a command without requiring the wake word. The window is
     * bounded so a tap cannot leave the device in a half-listening state.
     */
    fun triggerManualListen(): Boolean {
        if (!running || muted || processing) return false
        manualListen = true
        manualUntil = SystemClock.elapsedRealtime() + 12_000
        phraseAudio = null
        vad?.reset()
        paused = false
        setState(WakeState.LISTENING)
        runtime.updateServerState(stage = ServerStage.LISTENING)
        runtime.log.info("manual_listen", mapOf("source" to settings.getEnum("wake_source")))
        return true
    }

    suspend fun testWav(bytes: ByteArray): Map<String, Any?> {
        val started = SystemClock.elapsedRealtime()
        val result = runtime.speech.transcribeWav(bytes)
        val match = matcher.match(result.transcript, settings.getFloat("wake_phrase_threshold"))
        val identity = runtime.speech.identifyWav(bytes)
        return linkedMapOf(
            "transcript" to result.transcript,
            "matched" to match.matched,
            "phrase" to match.phrase,
            "score" to match.score,
            "command" to match.command,
            "identityStatus" to identity.status.name,
            "userId" to identity.userId,
            "identityScore" to identity.bestScore,
            "identityMargin" to identity.margin,
            "speechMs" to result.speechMs,
            "timings" to result.timings,
            "totalMs" to (SystemClock.elapsedRealtime() - started).toDouble(),
        )
    }

    private fun openRecord(): Boolean {
        val source = when (settings.getEnum("wake_source")) {
            "MIC" -> MediaRecorder.AudioSource.MIC
            "UNPROCESSED" -> MediaRecorder.AudioSource.UNPROCESSED
            "VOICE_COMMUNICATION" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        return try {
            val min = AudioRecord.getMinBufferSize(
                16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            val rec = AudioRecord(
                source, 16_000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, 16_000),
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                fail("audio_record_not_initialized")
                return false
            }
            rec.startRecording()
            record = rec
            thread(name = "wake-audio", priority = Process.THREAD_PRIORITY_AUDIO) {
                audioLoop(rec)
            }
            true
        } catch (e: Throwable) {
            fail("audio_record_failed: ${e.message}", e)
            false
        }
    }

    private fun closeRecord() {
        val rec = record ?: return
        record = null
        runCatching { rec.stop() }
        runCatching { rec.release() }
    }

    private fun audioLoop(rec: AudioRecord) {
        val shortBuffer = ShortArray(320)
        val vadFrame = FloatArray(512)
        var filled = 0
        while (running) {
            val n = try {
                rec.read(shortBuffer, 0, shortBuffer.size)
            } catch (_: Throwable) {
                break
            }
            if (n <= 0) continue
            val frame = FloatArray(n) { shortBuffer[it] / 32768f }
            val now = SystemClock.elapsedRealtime()
            if (manualListen && now > manualUntil && !processing) {
                manualListen = false
                if (state == WakeState.LISTENING) setState(WakeState.LISTENING)
            }
            if (now - lastMicUpdate >= 100) {
                lastMicUpdate = now
                val stage = runtime.serverState.value.stage
                if (stage == ServerStage.LISTENING || stage == ServerStage.WAKE) {
                    var sum = 0.0
                    for (i in 0 until n) sum += shortBuffer[i].toDouble() * shortBuffer[i]
                    runtime.updateServerState(micLevel = (Math.sqrt(sum / n) / 32768.0).toFloat())
                }
            }
            if (paused || muted) {
                filled = 0
                ring.clear()
                checkFollowUp()
                SystemClock.sleep(10)
                continue
            }
            ring.append(frame)
            var offset = 0
            while (offset < n) {
                val take = minOf(512 - filled, n - offset)
                System.arraycopy(frame, offset, vadFrame, filled, take)
                filled += take
                offset += take
                if (filled == 512) {
                    processVadWindow(vadFrame)
                    filled = 0
                }
            }
            checkFollowUp()
        }
    }

    private fun processVadWindow(window: FloatArray) {
        val session = vad ?: return
        val segments = session.accept(window)
        if (segments.isEmpty()) return
        if (processing) return
        processing = true
        paused = true
        segmentEndedAt = SystemClock.elapsedRealtime()
        val segment = segments.last()
        // Do not flash the scene to LISTENING on every VAD segment: ambient
        // noise would make "Готов" blink. Manual tap and FOLLOW_UP set the
        // listening stage explicitly.
        // VAD trims the first ~minSpeechDuration; use the raw tail of the ring
        // for recognition so the first syllable of "РђС„РёРЅР°" is not lost.
        val raw = ring.last(settings.getInt("wake_trigger_max_ms") * 16)
        val pcm = if (raw.size > segment.size) raw else segment
        scope.launch {
            try {
                processSegment(pcm, segment)
            } catch (e: Throwable) {
                errors++
                lastError = e.message ?: e.javaClass.simpleName
                runtime.log.warn("wake_error", mapOf("error" to lastError))
                setState(WakeState.LISTENING)
                runtime.updateServerState(stage = ServerStage.ERROR, error = lastError)
            } finally {
                processing = false
                if (state == WakeState.LISTENING) {
                    vad?.reset()
                    paused = false
                } else if (state == WakeState.FOLLOW_UP) {
                    vad?.reset()
                    paused = false
                }
            }
        }
    }

    private suspend fun processSegment(pcm: FloatArray, identityPcm: FloatArray) {
        val strict = settings.getBool("wake_strict_voice")
        val followUp = state == WakeState.FOLLOW_UP
        val manual = manualListen
        manualListen = false
        manualUntil = 0
        if (manual) {
            val asr = runtime.speech.transcribeSamples(pcm)
            if (asr.text.isBlank()) {
                setState(WakeState.LISTENING)
                return
            }
            runtime.updateServerState(phrase = asr.text)
            val identity = runtime.speech.identifySamples(identityPcm)
            lastIdentity = identity.status.name
            lastIdentityScore = identity.bestScore
            lastIdentityMargin = identity.margin
            if (strict && identityPcm.size < settings.getInt("wake_min_id_speech_ms") * 16) {
                voiceRejects++
                setState(WakeState.LISTENING)
                return
            }
            if (strict && identity.status != IdentityStatus.RECOGNIZED) {
                voiceRejects++
                setState(WakeState.LISTENING)
                return
            }
            setState(WakeState.TRIGGERED)
            val pinUser = if (needsPin(asr.text)) requestPin(asr.text) else null
            if (needsPin(asr.text) && pinUser == null) {
                setState(WakeState.LISTENING)
                return
            }
            answer(asr.text, identity, pinUser)
            return
        }
        if (followUp) {
            val phrase = phraseAudio
            phraseAudio = null
            val idPcm = if (phrase == null || phrase.isEmpty()) {
                identityPcm
            } else {
                FloatArray(phrase.size + identityPcm.size).also {
                    System.arraycopy(phrase, 0, it, 0, phrase.size)
                    System.arraycopy(identityPcm, 0, it, phrase.size, identityPcm.size)
                }
            }
            val identity = runtime.speech.identifySamples(idPcm)
            lastIdentity = identity.status.name
            lastIdentityScore = identity.bestScore
            lastIdentityMargin = identity.margin
            if (strict && identityPcm.size < settings.getInt("wake_min_id_speech_ms") * 16) {
                voiceRejects++
                setState(WakeState.LISTENING)
                return
            }
            if (strict && identity.status != IdentityStatus.RECOGNIZED) {
                voiceRejects++
                setState(WakeState.LISTENING)
                return
            }
            val asr = runtime.speech.transcribeSamples(pcm)
            if (asr.text.isBlank()) {
                setState(WakeState.LISTENING)
                return
            }
            runtime.updateServerState(phrase = asr.text)
            val pinUser = if (needsPin(asr.text)) requestPin(asr.text) else null
            if (needsPin(asr.text) && pinUser == null) {
                setState(WakeState.LISTENING)
                return
            }
            answer(asr.text, identity, pinUser)
            return
        }

        val triggerSamples = settings.getInt("wake_trigger_max_ms") * 16
        val trigger = if (pcm.size > triggerSamples) pcm.copyOf(triggerSamples) else pcm
        val asr = runtime.speech.transcribeSamples(trigger)
        val match = matcher.match(asr.text, settings.getFloat("wake_phrase_threshold"))
        if (!match.matched) {
            phraseRejects++
            setState(WakeState.LISTENING)
            return
        }
        lastPhrase = match.phrase
        lastScore = match.score
        runtime.updateServerState(phrase = asr.text)
        triggers++
        // VAD segment is emitted after minSilence (350 ms); add it back so the
        // reported number is end-of-speech -> first signal/TTS.
        lastLatencyMs = ((SystemClock.elapsedRealtime() - segmentEndedAt) + 350).toDouble()
        if (match.command.isBlank()) {
            // Short phrase-only segment is not enough for a reliable speaker ID.
            // Go to FOLLOW_UP silently; keep the phrase audio and identify the
            // next command together with it.
            lastIdentity = ""
            phraseAudio = identityPcm.copyOf()
            setState(WakeState.FOLLOW_UP)
            followUpUntil = SystemClock.elapsedRealtime() + settings.getInt("wake_followup_ms")
            runtime.log.info("wake_phrase_only", mapOf(
                "phrase" to match.phrase, "score" to match.score,
            ))
            return
        }
        val identity = runtime.speech.identifySamples(identityPcm)
        lastIdentity = identity.status.name
        lastIdentityScore = identity.bestScore
        lastIdentityMargin = identity.margin
        if (strict && identityPcm.size < settings.getInt("wake_min_id_speech_ms") * 16) {
            voiceRejects++
            setState(WakeState.LISTENING)
            return
        }
        if (strict && identity.status != IdentityStatus.RECOGNIZED) {
            voiceRejects++
            setState(WakeState.LISTENING)
            return
        }
        lastIdentity = identity.status.name
        setState(WakeState.TRIGGERED)
        if (settings.getBool("wake_chime")) playChime()
        runtime.log.info("wake_triggered", mapOf(
            "phrase" to match.phrase, "score" to match.score,
            "identity" to identity.status.name,
            "userId" to (identity.userId ?: ""),
        ))
        val pinUser = if (needsPin(match.command)) requestPin(match.command) else null
        if (needsPin(match.command) && pinUser == null) {
            setState(WakeState.LISTENING)
            return
        }
        answer(match.command, identity, pinUser)
    }

    private fun needsPin(command: String): Boolean =
        settings.getBool("wake_pin_sensitive") && WakePolicy.isSensitive(command)

    private suspend fun requestPin(command: String): AuthenticatedPrincipal? {
        val deferred = CompletableDeferred<Boolean>()
        pinPrincipal = null
        runtime.pinPrompt.value = PinPrompt(
            id = UUID.randomUUID().toString(),
            title = "Подтверждение действия",
            command = command,
            expiresAt = System.currentTimeMillis() + 60_000,
        )
        runtime.pinSubmitHandler = { pin -> scope.launch { verifyPin(pin, deferred) } }
        runtime.pinCancelHandler = { deferred.complete(false) }
        setState(WakeState.COMMAND)
        runtime.updateServerState(stage = ServerStage.CONFIRM)
        runCatching {
            val wav = runtime.speech.synthesize("Введите PIN на экране")
            playWavBytes(wav, 1f)
        }
        val ok = withTimeoutOrNull(60_000) { deferred.await() } ?: false
        runtime.pinPrompt.value = null
        runtime.pinSubmitHandler = null
        runtime.pinCancelHandler = null
        val principal = pinPrincipal
        pinPrincipal = null
        if (!ok) {
            setState(WakeState.LISTENING)
            runtime.updateServerState(stage = ServerStage.CANCELLED, error = "")
            scope.launch {
                kotlinx.coroutines.delay(1_200)
                if (runtime.serverState.value.stage == ServerStage.CANCELLED) {
                    runtime.updateServerState(stage = ServerStage.IDLE)
                }
            }
        }
        return if (ok) principal else null
    }

    private suspend fun verifyPin(pin: String, deferred: CompletableDeferred<Boolean>) {
        val prompt = runtime.pinPrompt.value ?: return
        runtime.pinPrompt.value = prompt.copy(verifying = true, error = null)
        val device = runtime.localPrincipalForWake()
        val admin = runtime.adminUser()?.userId
        if (device == null || admin == null) {
            runtime.pinPrompt.value = prompt.copy(verifying = false, error = "Нет администратора")
            return
        }
        val login = withContext(Dispatchers.Default) {
            runtime.auth.login(admin, pin.trim(), device)
        }
        if (login == null) {
            runtime.pinPrompt.value = prompt.copy(verifying = false, error = "Неверный PIN")
            return
        }
        val principal = runtime.auth.authenticate(login.token)
        if (principal == null) {
            runtime.pinPrompt.value = prompt.copy(verifying = false, error = "Не удалось подтвердить")
            return
        }
        pinPrincipal = principal
        runtime.pinPrompt.value = null
        deferred.complete(true)
    }

    private suspend fun answer(
        text: String,
        identity: SpeakerIdentity,
        pinUser: AuthenticatedPrincipal? = null,
    ) {
        runtime.beginAnswer()
        setState(WakeState.THINKING)
        if (settings.getBool("wake_flash_screen")) runtime.requestDisplayWake()
        val principal = pinUser ?: runtime.localPrincipalForWake()
            ?: error("local device token is missing")
        val userId = pinUser?.userId
            ?: if (identity.status == IdentityStatus.RECOGNIZED) identity.userId else null
        val authLevel = when {
            pinUser != null -> AuthLevel.USER
            userId != null -> AuthLevel.VOICE
            else -> AuthLevel.DEVICE
        }
        val session = runtime.store.createSession(principal.deviceId, userId, identity.status, authLevel)
        val requestId = UUID.randomUUID().toString()
        runtime.traces.begin(
            requestId, userId ?: principal.userId, principal.deviceId, session.sessionId,
            runtime.availableToolNames(principal), runtime.llm.activeProvider()?.model.orEmpty(),
            origin = "wake",
        )
        runtime.traces.stage(requestId, "transcribed")
        runtime.traces.stage(requestId, "route")
        val request = CoreRequest(
            requestId = requestId,
            correlationId = requestId,
            sessionId = session.sessionId,
            deviceId = principal.deviceId,
            principal = principal,
            speakerIdentity = identity,
            authenticationLevel = authLevel,
            effectiveUserId = userId,
            inputType = InputType.AUDIO,
            content = text,
            timestamp = System.currentTimeMillis(),
            locale = "ru-RU",
            timezone = runtime.zone().id,
            origin = "wake",
            capabilities = runtime.availableToolNames(principal).toSet(),
            executionDeadline = System.currentTimeMillis() + 45_000,
        )
        if (runtime.serverState.value.stage == ServerStage.CANCELLED) {
            runtime.traces.finish(requestId, route = "cancelled", status = "cancelled", error = "cancelled")
            setState(WakeState.FOLLOW_UP)
            followUpUntil = SystemClock.elapsedRealtime() + settings.getInt("wake_followup_ms")
            return
        }
        val timer = QuickTimerCommand.parse(text)
        if (timer != null) {
            runtime.startQuickTimer(timer.seconds, timer.label)
            val reply = "Таймер на ${QuickTimerCommand.human(timer.seconds)} поставлен."
            runtime.updateServerState(stage = ServerStage.SPEAKING, reply = reply)
            runtime.traces.stage(requestId, "tool", "timer_quick")
            runtime.traces.finish(requestId, route = "timer_local", status = "ok", model = "")
            setState(WakeState.SPEAKING)
            runCatching {
                val wav = runtime.speech.synthesize(reply)
                runtime.traces.stage(requestId, "tts")
                playWavBytes(wav, 1f) { level -> runtime.updateServerState(ttsLevel = level) }
                runtime.traces.stage(requestId, "playback")
            }.onFailure {
                runtime.log.warn("wake_timer_tts_failed", mapOf("error" to (it.message ?: "tts")))
            }
            if (runtime.isAnswerCancelled()) {
                setState(WakeState.LISTENING)
                runtime.updateServerState(stage = ServerStage.IDLE)
                return
            }
            runtime.updateServerStageIf(ServerStage.SPEAKING, ServerStage.IDLE)
            setState(WakeState.FOLLOW_UP)
            followUpUntil = SystemClock.elapsedRealtime() + settings.getInt("wake_followup_ms")
            return
        }
        val result = try {
            runtime.orchestrator.handle(
                request,
                wantAudio = false,
                onTool = { name -> runtime.updateServerState(stage = ServerStage.TOOL, tool = toolDisplayName(name)) },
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
        if (runtime.isAnswerCancelled() || runtime.serverState.value.stage == ServerStage.CANCELLED) {
            runtime.traces.finish(requestId, route = result.route.orEmpty(), status = "cancelled", error = "cancelled")
            setState(WakeState.LISTENING)
            runtime.updateServerState(stage = ServerStage.IDLE)
            return
        }
        runtime.traces.stage(requestId, "generating")
        val answerText = result.text.orEmpty()
        runtime.updateServerState(stage = ServerStage.SPEAKING, reply = answerText)
        setState(WakeState.SPEAKING)
        var playbackError: String? = null
        if (answerText.isNotBlank()) {
            try {
                val wav = runtime.speech.synthesize(answerText)
                runtime.traces.stage(requestId, "tts")
                playWavBytes(wav, 1f) { level -> runtime.updateServerState(ttsLevel = level) }
                runtime.traces.stage(requestId, "playback")
            } catch (e: Throwable) {
                playbackError = e.message?.take(160) ?: "playback failed"
                runtime.log.warn("wake_playback_failed", mapOf("error" to playbackError))
            }
        }
        val usage = runtime.llm.usageFor(requestId)
        runtime.traces.finish(
            requestId,
            route = result.route.orEmpty(),
            model = runtime.llm.activeProvider()?.model.orEmpty(),
            reasoning = runtime.llm.reasoningFor(requestId),
            tokensIn = usage.first, tokensOut = usage.second,
            status = if (playbackError != null) "error" else result.status.name.lowercase(),
            error = result.error?.code ?: playbackError,
        )
        if (runtime.isAnswerCancelled()) {
            setState(WakeState.LISTENING)
            runtime.updateServerState(stage = ServerStage.IDLE)
            return
        }
        val commandError = result.error?.code ?: playbackError
        if (commandError != null) {
            setState(WakeState.LISTENING)
            runtime.updateServerState(stage = ServerStage.ERROR, error = commandError, ttsLevel = 0f)
            return
        }
        runtime.updateServerStageIf(ServerStage.SPEAKING, ServerStage.IDLE)
        setState(WakeState.FOLLOW_UP)
        followUpUntil = SystemClock.elapsedRealtime() + settings.getInt("wake_followup_ms")
    }

    private fun toolDisplayName(name: String): String = when {
        name.startsWith("time") -> "Время"
        name.startsWith("weather") -> "Погода"
        name.startsWith("memory") -> "Память"
        name.startsWith("email") || name.contains("mail") -> "Почта"
        name.startsWith("calendar") -> "Календарь"
        name.startsWith("timer") -> "Таймер"
        name.startsWith("alarm") -> "Будильник"
        name.startsWith("reminder") -> "Напоминание"
        name.contains("search") || name.contains("web") -> "Поиск"
        else -> name.take(40)
    }

    private fun checkFollowUp() {
        if (state != WakeState.FOLLOW_UP) return
        if (SystemClock.elapsedRealtime() < followUpUntil) return
        if (processing) return
        setState(WakeState.LISTENING)
        phraseAudio = null
        vad?.reset()
        paused = false
    }

    private fun playChime() {
        val rate = 48_000
        val count = (rate * 0.12f).toInt()
        val gain = (settings.getFloat("wake_chime_volume") / 100f).coerceIn(0f, 1f)
        val samples = FloatArray(count) { i ->
            val env = sin(PI * i / count).toFloat() * 0.25f * gain
            (sin(2.0 * PI * 880.0 * i / rate) * env).toFloat()
        }
        playWavBlocking(samples.wavBytes(rate))
    }

    private fun playWavBytes(bytes: ByteArray, volume: Float, onLevel: ((Float) -> Unit)? = null) {
        // Legacy STREAM_MUSIC path is the one Samsung definitely routes to the
        // speaker; the AudioTrack.Builder/assistant path was silent on this
        // device. Volume is applied by the caller through sample gain.
        playWavBlocking(bytes, onLevel)
    }

    private fun setState(next: WakeState) {
        synchronized(lock) { state = next }
        val status = runtime.wakeState.value
        runtime.wakeState.value = status.copy(
            state = next,
            listening = running && !muted && next in setOf(
                WakeState.LISTENING, WakeState.TRIGGERED, WakeState.COMMAND, WakeState.FOLLOW_UP,
            ),
            muted = muted,
            triggers = triggers,
            phraseRejects = phraseRejects,
            voiceRejects = voiceRejects,
            errors = errors,
            lastPhrase = lastPhrase,
            lastScore = lastScore,
            lastIdentity = lastIdentity,
            lastIdentityScore = lastIdentityScore,
            lastIdentityMargin = lastIdentityMargin,
            lastError = lastError,
            lastLatencyMs = lastLatencyMs,
        )
        val stage = when (next) {
            WakeState.OFF, WakeState.MUTED, WakeState.LISTENING -> ServerStage.IDLE
            WakeState.TRIGGERED -> ServerStage.WAKE
            WakeState.COMMAND -> ServerStage.CONFIRM
            WakeState.THINKING -> ServerStage.THINKING
            WakeState.SPEAKING -> ServerStage.SPEAKING
            WakeState.FOLLOW_UP -> ServerStage.LISTENING
            WakeState.ERROR -> ServerStage.ERROR
        }
        val current = runtime.serverState.value.stage
        if (current == ServerStage.CANCELLED && stage != ServerStage.IDLE) {
            // Keep the cancelled badge until the runtime's short timer returns
            // the scene to idle; do not let follow-up cleanup overwrite it.
            return
        }
        runtime.updateServerState(stage = stage, error = if (next == WakeState.ERROR) lastError else null)
    }

    private fun fail(message: String, cause: Throwable? = null) {
        errors++
        lastError = message
        runtime.log.warn("wake_failed", mapOf("error" to message))
        if (cause != null) runtime.log.error("wake_failed_detail", cause)
        setState(WakeState.ERROR)
    }
}
