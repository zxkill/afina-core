package dev.afina.core.wake

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.IdentityStatus
import dev.afina.core.model.InputType
import dev.afina.core.model.ServerStage
import dev.afina.core.model.SpeakerIdentity
import dev.afina.core.ui.pausePlayback
import dev.afina.core.ui.playWavBlocking
import dev.afina.core.ui.resumePlayback
import dev.afina.core.wavBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Desk wake-word controller: AudioRecord + Silero VAD + GigaAM CTC + matcher +
 * speaker identity + the existing orchestrator. It is intentionally a single
 * state machine: while the assistant thinks or speaks, microphone frames are
 * discarded (half-duplex), then the controller listens for a follow-up.
 *
 * Privacy: segment audio is kept only in RAM. Segments without a phrase are not
 * logged and not persisted; only counters are updated.
 */
class WakeController internal constructor(
    private val runtime: AssistantRuntime,
    private val openInput: () -> WakeInput,
    private val onInputError: () -> Unit = {},
) {
    constructor(context: Context, runtime: AssistantRuntime, onInputError: () -> Unit = {}) :
        this(runtime, { AndroidWakeInput(context, runtime.settings) }, onInputError)

    private val settings = runtime.settings
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val matcher = WakeMatcher { settings.wakePhrases() }
    private val ring = RingBuffer(16_000 * 32)
    private val stopRing = RingBuffer(16_000 * 2)

    @Volatile private var running = false
    @Volatile private var manualListen = false
    @Volatile private var manualUntil = 0L
    @Volatile private var lastMicUpdate = 0L
    @Volatile private var paused = false
    @Volatile private var muted = false
    @Volatile private var processing = false
    @Volatile private var state = WakeState.OFF
    @Volatile private var input: WakeInput? = null
    @Volatile private var segmentEpoch = 0L
    @Volatile private var bargeIn = false
    @Volatile private var bargeJob: Job? = null
    @Volatile private var stopWindowActive = false
    @Volatile private var stopWindowUntil = 0L
    @Volatile private var lastStopWindowAt = 0L
    @Volatile private var echoRatio = -1f
    @Volatile private var voiceWindows = 0
    private var reader: Thread? = null
    @Volatile private var segmentJob: Job? = null
    private var followUpUntil = 0L
    private var phraseAudio: FloatArray? = null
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
        if (running && state != WakeState.ERROR) return true
        if (running) stopCapture()
        muted = settings.getBool("wake_mute")
        running = true
        runtime.manualListenHandler = { triggerManualListen() }
        runtime.cancelAnswerHandler = { cancelCurrentAnswer("runtime_stop") }
        if (muted) {
            setState(WakeState.MUTED)
            return true
        }
        return startCapture()
    }

    private fun startCapture(): Boolean {
        if (reader?.isAlive == true) {
            fail("audio_record_busy")
            return false
        }
        lastError = ""
        val session = try {
            openInput()
        } catch (e: Exception) {
            fail("audio_record_failed: ${e.message}", e)
            return false
        }
        input = session
        paused = false
        setState(WakeState.LISTENING)
        try {
            reader = thread(name = "wake-audio") {
                try {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    audioLoop(session)
                } catch (e: Exception) {
                    if (input === session) {
                        input = null
                        segmentJob?.cancel()
                        fail("audio_record_read_failed", e)
                        onInputError()
                    }
                } finally {
                    session.close()
                }
            }
        } catch (e: Throwable) {
            input = null
            session.close()
            fail("audio_thread_failed", e)
            return false
        }
        runtime.log.info("wake_started", mapOf(
            "source" to settings.getEnum("wake_source"),
            "vadLoadMs" to session.loadMs,
            "aec" to session.echoCancel,
            "agc" to session.gainControl,
            "phrases" to settings.wakePhrases().size,
            "strict" to settings.getBool("wake_strict_voice"),
        ))
        Log.i("AfinaWake", "started source=${settings.getEnum("wake_source")} aec=${session.echoCancel} agc=${session.gainControl}")
        return true
    }

    fun stop() {
        running = false
        runtime.manualListenHandler = null
        runtime.cancelAnswerHandler = null
        stopCapture()
        setState(WakeState.OFF)
    }

    private fun stopCapture() {
        paused = true
        bargeIn = false
        bargeJob?.cancel()
        bargeJob = null
        stopWindowActive = false
        runCatching { resumePlayback() }
        segmentEpoch++
        val old = input
        input = null
        segmentJob?.cancel()
        runCatching { old?.stop() }
        // The reader owns both native objects. Never free them underneath read/accept.
        reader?.join(250)
        segmentJob?.cancel()
        segmentJob = null
        processing = false
        manualListen = false
        phraseAudio = null
        ring.clear()
    }

    fun release() {
        stop()
        scope.cancel()
    }

    /** Re-reads wake_mute; called from settings UI and the notification action. */
    fun refreshMute() {
        val next = settings.getBool("wake_mute")
        if (!running || (next == muted && state != WakeState.ERROR)) return
        muted = next
        stopCapture()
        if (muted) setState(WakeState.MUTED) else startCapture()
    }

    /**
     * Short tap on the dashboard scene: wait for the next speech segment and
     * treat it as a command without requiring the wake word. The window is
     * bounded so a tap cannot leave the device in a half-listening state.
     */
    fun triggerManualListen(): Boolean {
        if (!running || muted || processing || input == null) return false
        manualListen = true
        manualUntil = SystemClock.elapsedRealtime() + 12_000
        phraseAudio = null
        ring.clear()
        input?.reset()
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

    private fun audioLoop(session: WakeInput) {
        val shortBuffer = ShortArray(320)
        val vadFrame = FloatArray(512)
        var filled = 0
        var stopFilled = 0
        var failures = 0
        while (input === session) {
            val n = session.read(shortBuffer)
            if (input !== session) break
            if (n <= 0) {
                check(++failures < 3) { "AudioRecord.read: $n" }
                SystemClock.sleep(20)
                continue
            }
            failures = 0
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
                if (stopWindowActive && now > stopWindowUntil && bargeJob?.isActive != true) {
                    stopWindowActive = false
                    echoRatio = -1f
                    voiceWindows = 0
                    runCatching { resumePlayback() }
                    Log.i("AfinaWake", "listen_window timeout")
                }
                val watchStop = !muted && bargeIn && input === session &&
                    (state == WakeState.THINKING || state == WakeState.SPEAKING) &&
                    !runtime.isEffectivelyLocked()
                if (watchStop) {
                    // The answer runs on another coroutine; keep the same VAD
                    // session busy so a short "стоп" can be segmented mid-answer.
                    var offset = 0
                    while (offset < n && bargeIn && input === session) {
                        val take = minOf(512 - stopFilled, n - offset)
                        System.arraycopy(frame, offset, vadFrame, stopFilled, take)
                        offset += take
                        stopFilled += take
                        if (stopFilled == 512) {
                            stopFilled = 0
                            stopRing.append(vadFrame)
                            if (!checkVoiceGate(vadFrame)) {
                                detectStopSegment(session, vadFrame)
                            }
                        }
                    }
                } else {
                    stopFilled = 0
                }
                filled = 0
                ring.clear()
                checkFollowUp()
                SystemClock.sleep(10)
                continue
            }
            var offset = 0
            while (offset < n && !paused && input === session) {
                val take = minOf(512 - filled, n - offset)
                System.arraycopy(frame, offset, vadFrame, filled, take)
                filled += take
                offset += take
                if (filled == 512) {
                    ring.append(vadFrame)
                    processVadWindow(session, vadFrame)
                    filled = 0
                }
            }
            checkFollowUp()
        }
    }

    private fun processVadWindow(session: WakeInput, window: FloatArray) {
        val segments = session.accept(window)
        if (segments.isEmpty()) return
        if (processing || paused || input !== session) return
        processing = true
        paused = true
        segmentEndedAt = SystemClock.elapsedRealtime()
        val epoch = ++segmentEpoch
        val segment = segments.last()
        val pcm = ring.withPreRoll(segment.samples, segment.samplesSinceStart, settings.getInt("wake_preroll_ms") * 16)
        segmentJob = scope.launch {
            try {
                if (input === session && epoch == segmentEpoch) processSegment(pcm, segment.samples, epoch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (input !== session || epoch != segmentEpoch) return@launch
                errors++
                lastError = e.message ?: e.javaClass.simpleName
                runtime.log.warn("wake_error", mapOf("error" to lastError))
                setState(WakeState.LISTENING)
                runtime.updateServerState(stage = ServerStage.ERROR, error = lastError)
            } finally {
                if (input === session && epoch == segmentEpoch) {
                    bargeIn = false
                    bargeJob = null
                    if (stopWindowActive) {
                        stopWindowActive = false
                        runCatching { resumePlayback() }
                    }
                    echoRatio = -1f
                    voiceWindows = 0
                    processing = false
                    if (state == WakeState.LISTENING || state == WakeState.FOLLOW_UP) {
                        session.reset()
                        session.resetStop()
                        ring.clear()
                        paused = false
                    }
                }
            }
        }
    }

    private suspend fun processSegment(pcm: FloatArray, identityPcm: FloatArray, epoch: Long) {
        if (epoch != segmentEpoch) return
        if (runtime.isEffectivelyLocked()) {
            manualListen = false
            manualUntil = 0
            setState(WakeState.LISTENING)
            return
        }
        val strict = settings.getBool("wake_strict_voice")
        val followUp = state == WakeState.FOLLOW_UP
        val manual = manualListen
        manualListen = false
        manualUntil = 0
        if (manual) {
            val asr = runtime.speech.transcribeSamples(pcm)
            if (epoch != segmentEpoch) return
            if (asr.text.isBlank()) {
                setState(WakeState.LISTENING)
                return
            }
            runtime.updateServerState(phrase = asr.text)
            val identity = runtime.speech.identifySamples(identityPcm)
            if (epoch != segmentEpoch) return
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
            answer(asr.text, identity, epoch)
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
            if (epoch != segmentEpoch) return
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
            if (epoch != segmentEpoch) return
            if (asr.text.isBlank()) {
                setState(WakeState.LISTENING)
                return
            }
            runtime.updateServerState(phrase = asr.text)
            answer(asr.text, identity, epoch)
            return
        }

        val triggerSamples = settings.getInt("wake_trigger_max_ms") * 16
        val (text, match) = matcher.recognize(pcm, triggerSamples, settings.getFloat("wake_phrase_threshold")) {
            runtime.speech.transcribeSamples(it).text
        }
        currentCoroutineContext().ensureActive()
        if (epoch != segmentEpoch) return
        if (!match.matched) {
            phraseRejects++
            setState(WakeState.LISTENING)
            return
        }
        lastPhrase = match.phrase
        lastScore = match.score
        runtime.updateServerState(phrase = text)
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
        if (epoch != segmentEpoch) return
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
        answer(match.command, identity, epoch)
    }

    private suspend fun answer(
        text: String,
        identity: SpeakerIdentity,
        epoch: Long,
    ) {
        currentCoroutineContext().ensureActive()
        if (epoch != segmentEpoch) return
        val answerStartedAt = SystemClock.elapsedRealtime()
        runtime.beginAnswer()
        setState(WakeState.THINKING)
        runtime.updateServerState(stage = ServerStage.THINKING)
        armStopWatcher()
        if (settings.getBool("wake_flash_screen")) runtime.requestDisplayWake()
        val principal = runtime.localPrincipalForWake()
            ?: error("local device token is missing")
        // While the access lock is open any voice is trusted as the owner's
        // command. Speaker identity remains audit data, not a second gate.
        val ownerId = runtime.currentUser()?.userId ?: runtime.adminUser()?.userId
        val userId = ownerId ?: if (identity.status == IdentityStatus.RECOGNIZED) identity.userId else null
        val authLevel = if (ownerId != null) AuthLevel.USER else AuthLevel.DEVICE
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
            local = true,
        )
        val result = try {
            runtime.orchestrator.handle(
                request,
                wantAudio = false,
                onTool = { name ->
                    if (epoch == segmentEpoch) {
                        runtime.updateServerState(stage = ServerStage.TOOL, tool = toolDisplayName(name))
                    }
                },
                onToolDone = { _, _ ->
                    if (epoch == segmentEpoch) runtime.updateServerState(stage = ServerStage.THINKING)
                },
            )
        } catch (e: CancellationException) {
            runtime.finishTrace(requestId, status = "cancelled", error = "cancelled")
            throw e
        } catch (e: Throwable) {
            runtime.updateServerState(stage = ServerStage.ERROR, error = e.message?.take(120) ?: "error")
            runtime.finishTrace(
                requestId, status = "error", error = e.message?.take(160),
            )
            throw e
        }
        currentCoroutineContext().ensureActive()
        if (epoch != segmentEpoch) {
            runtime.finishTrace(requestId, route = result.route.orEmpty(), status = "cancelled", error = "cancelled")
            return
        }
        if (runtime.isAnswerCancelled() || runtime.serverState.value.stage == ServerStage.CANCELLED) {
            runtime.finishTrace(requestId, route = result.route.orEmpty(), status = "cancelled", error = "cancelled")
            setState(WakeState.LISTENING)
            runtime.updateServerState(stage = ServerStage.IDLE)
            return
        }
        runtime.traces.stage(requestId, "answer")
        val answerText = result.text.orEmpty()
        if (epoch != segmentEpoch) {
            runtime.finishTrace(requestId, route = result.route.orEmpty(), status = "cancelled", error = "cancelled")
            return
        }
        runtime.updateServerState(stage = ServerStage.SPEAKING, reply = answerText)
        setState(WakeState.SPEAKING)
        var playbackError: String? = null
        if (answerText.isNotBlank()) {
            try {
                val ttsStarted = SystemClock.elapsedRealtime()
                val wav = runtime.speech.synthesize(answerText)
                runtime.metrics.observe("wake.tts_ms", (SystemClock.elapsedRealtime() - ttsStarted).toDouble())
                currentCoroutineContext().ensureActive()
                if (epoch != segmentEpoch) {
                    runtime.finishTrace(requestId, route = result.route.orEmpty(), status = "cancelled", error = "cancelled")
                    return
                }
                runtime.traces.stage(requestId, "tts")
                val perceivedStart = segmentEndedAt.takeIf { it > 0 } ?: answerStartedAt
                runtime.metrics.observe("wake.first_audio_ms", (SystemClock.elapsedRealtime() - perceivedStart).toDouble())
                runtime.traces.stage(requestId, "first_audio")
                playWavBytes(wav, 1f) { level -> runtime.updateServerState(ttsLevel = level) }
                runtime.traces.stage(requestId, "playback")
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                runtime.finishTrace(requestId, status = "cancelled", error = "cancelled")
                throw e
            } catch (e: Throwable) {
                playbackError = e.message?.take(160) ?: "playback failed"
                runtime.log.warn("wake_playback_failed", mapOf("error" to playbackError))
            }
        }
        if (epoch != segmentEpoch) {
            runtime.finishTrace(requestId, route = result.route.orEmpty(), status = "cancelled", error = "cancelled")
            return
        }
        runtime.metrics.observe("wake.answer_ms", (SystemClock.elapsedRealtime() - answerStartedAt).toDouble())
        val usage = runtime.llm.usageFor(requestId)
        runtime.finishTrace(
            requestId,
            route = result.route.orEmpty(),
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

    /**
     * Arms the stop-word watcher for the answer that is about to run. The same
     * capture session keeps producing frames; while the answer is thinking or
     * speaking they are fed back into the VAD instead of being discarded.
     */
    private fun armStopWatcher() {
        if (!settings.getBool("wake_stop_voice")) return
        bargeIn = true
        bargeJob = null
        stopWindowActive = false
        lastStopWindowAt = 0
        echoRatio = -1f
        voiceWindows = 0
        stopRing.clear()
        input?.reset()
        input?.resetStop()
    }

    /**
     * Energy gate tuned against the currently playing TTS chunk. It catches a
     * user who speaks over the answer even before ASR can make sense of the
     * echo, and immediately opens an echo-free listening window.
     */
    private fun checkVoiceGate(window: FloatArray): Boolean {
        if (state != WakeState.SPEAKING || stopWindowActive) return false
        val tts = runtime.serverState.value.ttsLevel
        if (tts < 0.02f) {
            voiceWindows = 0
            return false
        }
        var sum = 0.0
        for (value in window) sum += value.toDouble() * value
        val mic = sqrt(sum / window.size).toFloat()
        if (mic < 0.004f) {
            voiceWindows = 0
            return false
        }
        val ratio = mic / tts
        val base = echoRatio
        if (base < 0f) {
            echoRatio = ratio
            return false
        }
        if (ratio <= base * 1.3f) echoRatio = base * 0.99f + ratio * 0.01f
        if (ratio > base * 1.2f + 0.005f) {
            voiceWindows = minOf(voiceWindows + 1, 12)
        } else {
            voiceWindows = maxOf(voiceWindows - 1, 0)
        }
        if (voiceWindows < 5) return false
        voiceWindows = 0
        if (!openStopWindow()) return false
        Log.i("AfinaWake", "level_window mic=$mic tts=$tts ratio=$ratio base=$base")
        return true
    }

    private fun detectStopSegment(session: WakeInput, window: FloatArray) {
        if (!bargeIn || input !== session) return
        if (state != WakeState.THINKING && state != WakeState.SPEAKING) return
        val segments = session.acceptStop(window)
        if (segments.isEmpty()) return
        if (bargeJob?.isActive == true) return
        val segment = segments.lastOrNull { it.samples.size in 1_600..64_000 }
        if (segment == null) {
            Log.d("AfinaWake", "stop_segment_skipped sizes=${segments.joinToString(",") { it.samples.size.toString() }}")
            return
        }
        val ms = segment.samples.size * 1000 / 16_000
        val pcm = stopRing.withPreRoll(
            segment.samples, segment.samplesSinceStart,
            minOf(settings.getInt("wake_preroll_ms"), 200) * 16,
        )
        val answer = if (state == WakeState.SPEAKING) runtime.serverState.value.lastReply else ""
        val epoch = segmentEpoch
        val job = scope.launch {
            try {
                val text = runtime.speech.transcribeSamples(pcm).text
                val match = StopPhrase.match(text, answer)
                if (match != null) {
                    if (epoch != segmentEpoch || !bargeIn || input !== session) return@launch
                    if (state != WakeState.THINKING && state != WakeState.SPEAKING) return@launch
                    Log.i("AfinaWake", "voice_stop stage=${state.name} ms=$ms prefixed=${match.prefixed}")
                    runtime.log.info("wake_stop", mapOf(
                        "text" to text.take(80),
                        "speechMs" to ms,
                        "stage" to state.name,
                        "prefixed" to match.prefixed,
                    ))
                    runtime.stopAnswer()
                    return@launch
                }
                val echo = StopPhrase.isEcho(text, answer)
                // Temporary diagnostic for tuning barge-in; remove the text
                // before a public release.
                Log.d("AfinaWake", "stop_candidate_rejected tokens=${WakeMatcher.tokenize(text).size} echo=$echo ms=$ms text=${text.take(60)}")
                if (state == WakeState.SPEAKING && !echo && text.isNotBlank() &&
                    WakeMatcher.tokenize(text).size <= 6 &&
                    epoch == segmentEpoch && bargeIn && input === session &&
                    !runtime.isEffectivelyLocked()
                ) {
                    openStopWindow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                runtime.log.warn("wake_stop_failed", mapOf(
                    "error" to (e.message ?: e.javaClass.simpleName).take(120),
                ))
            }
        }
        bargeJob = job
        job.invokeOnCompletion { if (bargeJob === job) bargeJob = null }
    }

    /**
     * Pauses the speaker for a short clean listening window. The user hears
     * silence and can repeat "стоп" without competing with the answer; if no
     * stop arrives, playback resumes where it left off.
     */
    @Synchronized
    private fun openStopWindow(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (stopWindowActive || now - lastStopWindowAt < 2_500) return false
        if (!bargeIn || state != WakeState.SPEAKING || runtime.isEffectivelyLocked()) return false
        stopWindowActive = true
        stopWindowUntil = now + 3_500
        lastStopWindowAt = now
        echoRatio = -1f
        voiceWindows = 0
        runCatching { input?.resetStop() }
        stopRing.clear()
        pausePlayback()
        Log.i("AfinaWake", "listen_window open")
        return true
    }

    /**
     * Cancels the local answer job and puts the voice loop back into listening.
     * Called by [AssistantRuntime.stopAnswer], so the dashboard button and the
     * spoken "стоп" share one cancellation path.
     */
    private fun cancelCurrentAnswer(reason: String) {
        val active = segmentJob != null || state == WakeState.THINKING || state == WakeState.SPEAKING
        if (!active) return
        segmentEpoch++
        bargeIn = false
        bargeJob = null
        stopWindowActive = false
        echoRatio = -1f
        voiceWindows = 0
        val job = segmentJob
        segmentJob = null
        job?.cancel(CancellationException(reason))
        processing = false
        phraseAudio = null
        manualListen = false
        manualUntil = 0
        runCatching { input?.reset() }
        paused = false
        if (state == WakeState.THINKING || state == WakeState.SPEAKING) {
            setState(WakeState.LISTENING)
        }
        Log.i("AfinaWake", "answer_cancelled reason=$reason")
        runtime.log.info("wake_answer_cancelled", mapOf("reason" to reason))
    }

    private fun toolDisplayName(name: String): String = when {
        name.startsWith("time") -> "Время"
        name.startsWith("weather") -> "Погода"
        name.startsWith("memory") -> "Память"
        name.startsWith("email") || name.contains("mail") -> "Почта"
        name.startsWith("calendar") -> "Календарь"
        name.startsWith("timer") -> "Таймер"
        name.startsWith("alarm") -> "Будильник"
        name.contains("search") || name.contains("web") -> "Поиск"
        else -> name.take(40)
    }

    private fun checkFollowUp() {
        if (state != WakeState.FOLLOW_UP) return
        if (SystemClock.elapsedRealtime() < followUpUntil) return
        if (processing || paused) return
        setState(WakeState.LISTENING)
        phraseAudio = null
        ring.clear()
        input?.reset()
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
