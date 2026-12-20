package dev.afina.core.app

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import dev.afina.core.R
import dev.afina.core.WavReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.max

class MainActivity : AppCompatActivity() {
    private lateinit var runtime: AssistantRuntime
    private lateinit var api: LocalApi
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var statusText: TextView
    private lateinit var serverText: TextView
    private lateinit var authText: TextView
    private lateinit var responseText: TextView
    private lateinit var activityText: TextView
    private lateinit var voiceText: TextView
    private lateinit var adminText: TextView
    private lateinit var bootstrapText: TextView
    private lateinit var memoryText: TextView
    private lateinit var memorySearchField: EditText
    private lateinit var memoryFactField: EditText
    private lateinit var memoryPasswordField: EditText
    private lateinit var memoryIdField: EditText
    private lateinit var userField: EditText
    private lateinit var pinField: EditText
    private lateinit var messageField: EditText
    private lateinit var newUserField: EditText
    private lateinit var newUserNameField: EditText
    private lateinit var newUserPinField: EditText
    private lateinit var newUserRoleField: EditText
    private lateinit var baseUrlField: EditText
    private lateinit var modelField: EditText
    private lateinit var keyField: EditText
    private lateinit var llmProfileIdField: EditText
    private lateinit var llmProfileSpinner: Spinner
    private lateinit var llmModelSpinner: Spinner
    private var profileIds: List<String> = emptyList()
    private var providersJson: List<JsonObject> = emptyList()
    private lateinit var llmNameField: EditText
    private lateinit var llmTaskField: EditText
    private lateinit var llmVendorField: EditText
    private lateinit var llmContextField: EditText
    private lateinit var llmOutputField: EditText
    private lateinit var llmTemperatureField: EditText
    private lateinit var llmReasoningField: EditText
    private lateinit var llmHeadersField: EditText
    private lateinit var webIdField: EditText
    private lateinit var webTypeField: EditText
    private lateinit var webBaseField: EditText
    private lateinit var webKeyField: EditText
    private lateinit var voiceAnswer: CheckBox
    private lateinit var voiceButton: Button

    private var recorder: AudioRecord? = null
    private var recording = false
    private var recordThread: Thread? = null
    private val pcm = ByteArrayOutputStream()
    private var sessionId: String? = null
    private var currentUserId: String? = null
    private var lastWav: ByteArray? = null
    private var pollJob: Job? = null
    private var streamJob: Job? = null
    private val audioQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    @Volatile private var audioPlaying = false
    @Volatile private var audioTrack: AudioTrack? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = CoreApp.runtime
        api = LocalApi(runtime)
        sessionId = runtime.tokens.get("session_id")
        buildUi()
        requestPermissions()
        startCoreService()
        scope.launch { refreshStatus() }
        pollJob = scope.launch {
            while (isActive) {
                delay(5000)
                refreshStatus()
            }
        }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        stopRecording(discard = true)
        scope.cancel()
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 48)
        }
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        root.addView(title("Афина — диагностика сервера"))
        statusText = text("Сервер: проверка…")
        root.addView(statusText)

        root.addView(section("Сервер"))
        serverText = text("—")
        root.addView(serverText)
        root.addView(button("Запустить сервер") { startCoreService() })
        root.addView(button("Остановить сервер") {
            startService(Intent(this, AssistantService::class.java).setAction(AssistantService.ACTION_STOP))
            scope.launch { delay(500); refreshStatus() }
        })
        root.addView(button("Показать код сопряжения") {
            bootstrapText.text = runtime.auth.newPairingCode().code
        })
        bootstrapText = text("Код сопряжения скрыт")
        root.addView(bootstrapText)
        root.addView(button("Показать отпечаток TLS") {
            val fp = runtime.tlsFingerprint.ifBlank { "Сервер не запущен" }
            Toast.makeText(this, fp, Toast.LENGTH_LONG).show()
        })

        root.addView(section("Пользователь"))
        userField = edit("userId (admin / alice / bob)", InputType.TYPE_CLASS_TEXT)
        pinField = edit("PIN", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        root.addView(userField)
        root.addView(pinField)
        authText = text("Не выполнен вход")
        root.addView(authText)
        root.addView(button("Войти по PIN") { login() })
        root.addView(button("Step-up (5 минут)") { stepUp() })
        root.addView(button("Выйти") {
            runtime.clearUserToken()
            runtime.tokens.remove("strong_token")
            authText.text = "Вход выполнен: нет"
        })

        root.addView(section("Пользователи"))
        newUserField = edit("Новый userId", InputType.TYPE_CLASS_TEXT)
        newUserNameField = edit("Отображаемое имя", InputType.TYPE_CLASS_TEXT)
        newUserPinField = edit("PIN (4+ цифры)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        newUserRoleField = edit("Роль: USER / ADMIN / GUEST", InputType.TYPE_CLASS_TEXT)
        root.addView(newUserField); root.addView(newUserNameField)
        root.addView(newUserPinField); root.addView(newUserRoleField)
        root.addView(button("Создать пользователя") { createUser() })
        root.addView(button("Список пользователей") { loadUsers() })
        root.addView(button("Сохранить последнюю запись как голосовой образец") { enrollLastVoice() })
        root.addView(text("Голосовой образец привязывается к текущему вошедшему пользователю. Записывайте только с согласия человека."))

        root.addView(section("Текстовый диалог"))
        messageField = edit("Например: который час", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        root.addView(messageField)
        voiceAnswer = CheckBox(this).apply { text = "Синтезировать голосовой ответ"; isChecked = false }
        root.addView(voiceAnswer)
        root.addView(button("Отправить") { sendText() })
        root.addView(button("Остановить ответ") { stopStreaming() })
        activityText = text("Готов")
        root.addView(activityText)
        responseText = text("Ответ появится здесь")
        root.addView(responseText)

        root.addView(section("Голосовой диалог (push-to-talk)"))
        voiceText = text("Нажмите «Говорить», затем «Стоп».")
        root.addView(voiceText)
        voiceButton = button("Говорить") { toggleRecording() }
        root.addView(voiceButton)

        root.addView(section("Память"))
        memoryText = text("Память: войдите по PIN.")
        root.addView(memoryText)
        memorySearchField = edit("Поиск по памяти", InputType.TYPE_CLASS_TEXT)
        memoryFactField = edit("Запомнить факт: например, «Я люблю зелёный чай»", InputType.TYPE_CLASS_TEXT)
        memoryPasswordField = edit("Пароль для экспорта/импорта (мин. 8 символов)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        memoryIdField = edit("ID воспоминания для удаления", InputType.TYPE_CLASS_TEXT)
        root.addView(memorySearchField)
        root.addView(button("Показать память") { loadMemory() })
        root.addView(button("Найти") { searchMemory() })
        root.addView(memoryFactField)
        root.addView(button("Запомнить факт") { addMemory() })
        root.addView(memoryIdField)
        root.addView(button("Удалить по ID") { deleteMemory() })
        root.addView(button("Профиль") { loadProfile() })
        root.addView(button("Проекты") { loadProjects() })
        root.addView(memoryPasswordField)
        root.addView(button("Экспорт памяти в файл") { exportMemory() })
        root.addView(button("Импорт памяти из файла") { importMemory() })
        root.addView(button("Облако памяти: выключить") { setMemoryCloud(false) })
        root.addView(button("Облако памяти: включить") { setMemoryCloud(true) })

        root.addView(section("Администрирование"))
        adminText = text("Диагностика и управление доступны администратору.")
        root.addView(adminText)
        root.addView(button("Диагностика") { loadDiagnostics() })
        root.addView(button("Политика безопасности") { loadPolicy() })
        root.addView(button("Устройства") { loadDevices() })
        root.addView(button("Остановить фоновые задачи") {
            runApi("Фон остановлен") { api.stopBackground() }
        })
        root.addView(button("Возобновить фоновые задачи") {
            runApi("Фон возобновлён") { api.resumeBackground() }
        })

        root.addView(section("Языковые модели"))
        llmProfileIdField = edit("ID профиля (пусто = новый)", InputType.TYPE_CLASS_TEXT)
        llmNameField = edit("Название профиля", InputType.TYPE_CLASS_TEXT)
        baseUrlField = edit("https://api.openai.com/v1", InputType.TYPE_CLASS_TEXT)
        modelField = edit("deepseek-v4.1-flash", InputType.TYPE_CLASS_TEXT)
        keyField = edit("API key (не отображается после сохранения)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        root.addView(llmProfileIdField)
        llmProfileSpinner = Spinner(this)
        root.addView(llmProfileSpinner)
        root.addView(button("Выбрать профиль из списка") { applySelectedProfile() })
        root.addView(llmNameField)
        root.addView(baseUrlField)
        root.addView(modelField)
        root.addView(keyField)
        root.addView(button("Показать профили") { loadLlmProfiles() })
        root.addView(button("Шаблоны подключений") { showLlmTemplates() })
        root.addView(button("Сохранить профиль") { saveLlmProfile() })
        root.addView(button("Проверить профиль") { testLlmProfile() })
        root.addView(button("Сделать активным") { selectLlm() })
        root.addView(button("Сделать резервным") { fallbackLlm() })
        root.addView(button("Дублировать профиль") { duplicateLlm() })
        root.addView(button("Удалить профиль") { deleteLlm() })
        llmTaskField = edit("Задача: dialog/agent/memory/...", InputType.TYPE_CLASS_TEXT)
        root.addView(llmTaskField)
        root.addView(button("Назначить задачу") { assignLlmTask() })
        llmModelSpinner = Spinner(this)
        root.addView(llmModelSpinner)
        root.addView(button("Загрузить модели профиля") { loadModelsForSelected() })
        root.addView(button("Выбрать модель") {
            val m = llmModelSpinner.selectedItem?.toString()
            if (!m.isNullOrBlank()) modelField.setText(m)
        })
        root.addView(button("Список моделей") { listLlmModels() })
        root.addView(button("Использование OpenCode Go") { llmUsage() })
        root.addView(button("Режим: экономный") { setMode("economy") })
        root.addView(button("Режим: обычный") { setMode("normal") })
        root.addView(button("Режим: исследовательский") { setMode("research") })
        root.addView(text("Ключи шифруются в Android Keystore, не возвращаются API, не входят в backup памяти и не пишутся в журналы. Смена Base URL не переносит старый ключ автоматически."))

        root.addView(section("Веб-поиск"))
        webIdField = edit("ID поискового профиля (пусто = новый)", InputType.TYPE_CLASS_TEXT)
        webTypeField = edit("Тип: brave|tavily|searxng|mock", InputType.TYPE_CLASS_TEXT)
        webBaseField = edit("Base URL поискового API", InputType.TYPE_CLASS_TEXT)
        webKeyField = edit("Поисковый API key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        root.addView(webIdField); root.addView(webTypeField); root.addView(webBaseField); root.addView(webKeyField)
        root.addView(button("Показать поисковые профили") { loadWebProfiles() })
        root.addView(button("Сохранить поисковый профиль") { saveWebProfile() })
        root.addView(button("Проверить поиск") { testWebProfile() })
        root.addView(button("Сделать поиск активным") { selectWebProfile() })
        root.addView(button("Удалить поисковый профиль") { deleteWebProfile() })
        root.addView(text("Если поисковый провайдер не настроен, помощник честно сообщает о недоступности актуального поиска."))
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }

    private fun title(s: String) = TextView(this).apply {
        text = s; textSize = 21f; setPadding(0, 16, 0, 16)
    }

    private fun section(s: String) = TextView(this).apply {
        text = s; textSize = 17f; setPadding(0, 32, 0, 8)
    }

    private fun text(s: String) = TextView(this).apply {
        text = s; textSize = 14f; setPadding(0, 4, 0, 4)
    }

    private fun edit(hint: String, type: Int) = EditText(this).apply {
        this.hint = hint
        inputType = type
        setSingleLine((type and InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0)
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
    }

    private fun startCoreService() {
        val intent = Intent(this, AssistantService::class.java).setAction(AssistantService.ACTION_START)
        if (Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(this, intent) else startService(intent)
        scope.launch { delay(1500); refreshStatus() }
    }

    private fun requestPermissions() {
        val wanted = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wanted += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (wanted.isNotEmpty()) ActivityCompat.requestPermissions(this, wanted.toTypedArray(), 7)
    }

    private fun refreshStatus() {
        scope.launch {
            try {
                val s = api.status()
                statusText.text = "Сервер: работает • ${s.version} • uptime ${s.uptimeS} с"
                serverText.text = "LAN: https://${runtime.boundAddress}:8443\nloopback: http://127.0.0.1:8091\n" +
                    "TTS=${s.speech["tts"]} ASR=${s.speech["asr"]} speaker=${s.speech["speaker"]}\n" +
                    "очередь=${s.queueDepth} фон=${if (s.backgroundStopped) "остановлен" else "работает"}"
                authText.text = "Вход: ${s.userId ?: "нет"} • роль ${s.role} • ${s.authLevel}"
                currentUserId = s.userId
            } catch (e: Throwable) {
                statusText.text = "Сервер: не отвечает (${e.message})"
            }
        }
    }

    private fun login() {
        val user = userField.text.toString().trim()
        val pin = pinField.text.toString().trim()
        if (user.isBlank() || pin.isBlank()) { toast("Введите userId и PIN"); return }
        scope.launch {
            try {
                val r = api.login(user, pin)
                api.storeLogin(r)
                sessionId = r.sessionId
                authText.text = "Вход: ${r.userId} • ${r.role} • ${r.authLevel}"
                currentUserId = r.userId
                toast("Вход выполнен")
                refreshStatus()
            } catch (e: Throwable) { toast("Ошибка входа: ${e.message}") }
        }
    }

    private fun stepUp() {
        val pin = pinField.text.toString().trim()
        if (pin.isBlank()) { toast("Введите PIN"); return }
        scope.launch {
            try {
                val r = api.stepUp(pin)
                runtime.tokens.put("strong_token", r.token)
                toast("Step-up выполнен на 5 минут")
            } catch (e: Throwable) { toast("Step-up: ${e.message}") }
        }
    }

    private fun createUser() {
        val userId = newUserField.text.toString().trim()
        val name = newUserNameField.text.toString().trim().ifBlank { userId }
        val pin = newUserPinField.text.toString().trim()
        val role = try { dev.afina.core.model.Role.valueOf(newUserRoleField.text.toString().trim().uppercase().ifBlank { "USER" }) }
        catch (_: Throwable) { dev.afina.core.model.Role.USER }
        if (userId.isBlank() || pin.length < 4) { toast("Укажите userId и PIN (4+ цифры)"); return }
        scope.launch {
            try {
                api.createUser(userId, name, role, pin)
                adminText.text = "Пользователь $userId создан."
                toast("Пользователь создан")
                loadUsers()
            } catch (e: Throwable) { adminText.text = "Пользователи: ${e.message}" }
        }
    }

    private fun loadUsers() {
        scope.launch {
            try {
                adminText.text = api.users().joinToString("\n") {
                    "${it.userId} • ${it.displayName} • ${it.role}"
                }
            } catch (e: Throwable) { adminText.text = "Пользователи: ${e.message}" }
        }
    }

    private fun enrollLastVoice() {
        val wav = lastWav
        val userId = currentUserId
        if (wav == null) { toast("Сначала запишите голосовую фразу"); return }
        if (userId == null) { toast("Сначала войдите по PIN"); return }
        scope.launch {
            try {
                val r = api.enrollSpeaker(userId, wav)
                adminText.text = "Голосовой образец: $r"
                toast("Голосовой образец сохранён")
            } catch (e: Throwable) { adminText.text = "Голос: ${e.message}" }
        }
    }

    private fun sendText() {
        val text = messageField.text.toString().trim()
        if (text.isBlank()) return
        streamJob?.cancel()
        responseText.text = ""
        activityText.text = "Запрос отправлен…"
        val transcript = StringBuilder()
        streamJob = scope.launch {
            try {
                api.queryStream(text, voiceAnswer.isChecked, sessionId) { event ->
                    val type = event.str("type") ?: ""
                    when (type) {
                        "request_started" -> withContext(Dispatchers.Main) { activityText.text = "Думаю…" }
                        "thinking_started" -> withContext(Dispatchers.Main) { activityText.text = "Думаю…" }
                        "tool_started" -> {
                            val name = event.str("tool") ?: "инструмент"
                            withContext(Dispatchers.Main) { activityText.text = "Инструмент: $name" }
                        }
                        "tool_completed" -> withContext(Dispatchers.Main) { activityText.text = "Обрабатываю результат…" }
                        "text_delta" -> {
                            val piece = event.str("text") ?: ""
                            transcript.append(piece)
                            withContext(Dispatchers.Main) {
                                responseText.text = transcript.toString()
                                activityText.text = "Печатаю…"
                            }
                        }
                        "audio_chunk" -> {
                            val b64 = event.str("audioWavBase64") ?: return@queryStream
                            try { audioQueue.offer(Base64.getDecoder().decode(b64)) } catch (_: Throwable) {}
                            startAudioPlayer()
                        }
                        "confirmation_required" -> {
                            val id = event.str("confirmationId")
                            val prompt = event.str("prompt") ?: "Подтвердить действие?"
                            if (id != null) withContext(Dispatchers.Main) { showConfirmation(id, prompt) }
                        }
                        "response_completed" -> {
                            val finalText = event.str("text") ?: transcript.toString()
                            val status = event.str("status") ?: "OK"
                            val sid = event.str("sessionId")
                            if (sid != null) {
                                sessionId = sid
                                runtime.tokens.put("session_id", sid)
                            }
                            withContext(Dispatchers.Main) {
                                responseText.text = finalText
                                activityText.text = "Готово • $status"
                            }
                        }
                        "request_failed" -> {
                            val err = event.str("error") ?: "ошибка"
                            withContext(Dispatchers.Main) {
                                activityText.text = "Ошибка"
                                responseText.text = "Ошибка: $err"
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(Dispatchers.Main) { activityText.text = "Остановлено" }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    activityText.text = "Ошибка"
                    responseText.text = "Ошибка: ${e.message}"
                }
            }
        }
    }

    private fun stopStreaming() {
        streamJob?.cancel()
        streamJob = null
        audioQueue.clear()
        runCatching { runtime.liveConversation.handle(dev.afina.core.speech.LiveVoiceEvent.Interrupt(System.currentTimeMillis(), "stream_stop")) }
        try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.release() } catch (_: Throwable) {}
        audioTrack = null
        activityText.text = "Остановлено"
        try { runtime.speech.stopTts() } catch (_: Throwable) {}
    }

    private fun startAudioPlayer() {
        if (audioPlaying) return
        audioPlaying = true
        scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val wav = audioQueue.poll() ?: break
                    try {
                        val w = WavReader.read(wav)
                        val pcm = ShortArray(w.samples.size) {
                            (w.samples[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        }
                        val min = AudioTrack.getMinBufferSize(w.sampleRate,
                            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
                        val track = AudioTrack(
                            AudioManager.STREAM_MUSIC, w.sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, min, AudioTrack.MODE_STREAM,
                        )
                        audioTrack = track
                        val sentenceId = "main-stream-${System.nanoTime()}"
                        playPcmWithLive(track, pcm, w.sampleRate, sentenceId) { audioTrack === track }
                        if (audioTrack === track) audioTrack = null
                    } catch (e: Throwable) {
                        audioTrack = null
                        android.util.Log.e("MainActivity", "audio playback failed", e)
                    }
                }
            } finally {
                audioPlaying = false
            }
        }
    }

    private fun showConfirmation(id: String, prompt: String) {
        AlertDialog.Builder(this)
            .setTitle("Требуется подтверждение")
            .setMessage(prompt)
            .setPositiveButton("Подтвердить") { _, _ ->
                scope.launch {
                    try { applyResult(api.confirm(id, true)) }
                    catch (e: Throwable) { toast("Ошибка подтверждения: ${e.message}") }
                }
            }
            .setNegativeButton("Отменить") { _, _ ->
                scope.launch {
                    try { applyResult(api.confirm(id, false)) }
                    catch (e: Throwable) { toast(e.message ?: "error") }
                }
            }
            .show()
    }

    private suspend fun applyResult(result: dev.afina.core.model.CoreResult) {
        sessionId = result.sessionId ?: sessionId
        result.sessionId?.let { runtime.tokens.put("session_id", it) }
        val status = result.status.name
        val identity = result.identityStatus?.let { " • голос: $it" } ?: ""
        val skill = result.skillId?.let { " • $it" } ?: ""
        val text = buildString {
            append(result.text ?: result.error?.message ?: "Нет ответа")
            append("\n\n[").append(status).append(identity).append(skill)
            result.effectiveUserId?.let { append(" • ").append(it) }
            result.metrics["total"]?.let { append(" • ").append("%.0f".format(it)).append(" мс") }
            append("]")
        }
        responseText.text = text
        if (result.requiresConfirmation && result.confirmationId != null) {
            AlertDialog.Builder(this)
                .setTitle("Требуется подтверждение")
                .setMessage(result.text ?: "Подтвердить действие на авторизованном клиенте?")
                .setPositiveButton("Подтвердить") { _, _ ->
                    scope.launch {
                        try { applyResult(api.confirm(result.confirmationId, true)) }
                        catch (e: Throwable) { toast("Ошибка подтверждения: ${e.message}") }
                    }
                }
                .setNegativeButton("Отменить") { _, _ ->
                    scope.launch {
                        try { applyResult(api.confirm(result.confirmationId, false)) }
                        catch (e: Throwable) { toast(e.message ?: "error") }
                    }
                }
                .show()
        }
        result.audioWavBase64?.let { playWav(Base64.getDecoder().decode(it)) }
    }

    private fun toggleRecording() {
        if (recording) stopRecording(discard = false) else startRecording()
    }

    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(); toast("Нужно разрешение на микрофон"); return
        }
        try {
            val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(min, 6400))
            if (rec.state != AudioRecord.STATE_INITIALIZED) { toast("Микрофон недоступен"); rec.release(); return }
            pcm.reset()
            recorder = rec
            recording = true
            rec.startRecording()
            voiceButton.text = "Стоп"
            voiceText.text = "Запись… нажмите «Стоп» для отправки"
            recordThread = Thread {
                val buf = ShortArray(1600)
                while (recording) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        val bytes = ByteArray(n * 2)
                        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until n) bb.putShort(buf[i])
                        synchronized(pcm) { pcm.write(bytes) }
                    }
                }
            }.also { it.start() }
        } catch (e: Throwable) { toast("Ошибка записи: ${e.message}") }
    }

    private fun stopRecording(discard: Boolean) {
        if (!recording) return
        recording = false
        voiceButton.text = "Говорить"
        try { recorder?.stop() } catch (_: Throwable) {}
        try { recordThread?.join(1000) } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        recordThread = null
        if (discard) { pcm.reset(); return }
        val data = synchronized(pcm) { pcm.toByteArray() }
        if (data.size < 3200) { voiceText.text = "Слишком короткая запись"; return }
        voiceText.text = "Распознавание…"
        val wav = pcm16Wav(data, 16000)
        lastWav = wav
        scope.launch {
            try {
                val result = api.voice(wav, sessionId)
                applyResult(result)
                voiceText.text = "Распознано: ${result.transcript ?: "—"}"
            } catch (e: Throwable) {
                voiceText.text = "Ошибка голоса: ${e.message}"
            }
        }
    }

    private fun playWav(bytes: ByteArray) {
        scope.launch(Dispatchers.IO) {
            try {
                val wav = WavReader.read(bytes)
                val pcm = ShortArray(wav.samples.size) {
                    (wav.samples[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                }
                val min = AudioTrack.getMinBufferSize(wav.sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
                val track = AudioTrack(
                    AudioManager.STREAM_MUSIC, wav.sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, min, AudioTrack.MODE_STREAM,
                )
                val sentenceId = "main-wav-${System.nanoTime()}"
                playPcmWithLive(track, pcm, wav.sampleRate, sentenceId) {
                    runtime.liveConversation.state.value.sentenceId == sentenceId
                }
            } catch (e: Throwable) {
                android.util.Log.e("MainActivity", "playWav failed", e)
            }
        }
    }

    /** Streams actual PCM chunks and feeds lip-sync frames from the played audio; silence stays closed. */
    private suspend fun playPcmWithLive(
        track: AudioTrack,
        pcm: ShortArray,
        sampleRate: Int,
        sentenceId: String,
        isCurrent: () -> Boolean,
    ) {
        val durationMs = (pcm.size * 1000L / sampleRate.coerceAtLeast(1)).coerceAtLeast(1L)
        runtime.liveConversation.handle(
            dev.afina.core.speech.LiveVoiceEvent.TtsStart(sentenceId, durationMs, System.currentTimeMillis()),
        )
        try {
            track.play()
            val chunkSamples = (sampleRate * 50 / 1000).coerceAtLeast(160)
            var written = 0
            while (written < pcm.size) {
                if (!isCurrent()) break
                if (!runtime.liveConversation.state.value.speaking ||
                    runtime.liveConversation.state.value.sentenceId != sentenceId) break
                val count = minOf(chunkSamples, pcm.size - written)
                val mouth = dev.afina.core.speech.LipSync.mouthOpenFromShorts(pcm, written, count)
                track.write(pcm, written, count, AudioTrack.WRITE_BLOCKING)
                written += count
                val playedMs = (written * 1000L / sampleRate.coerceAtLeast(1)).coerceAtMost(durationMs)
                runtime.liveConversation.handle(
                    dev.afina.core.speech.LiveVoiceEvent.TtsAudioFrame(
                        sentenceId, System.currentTimeMillis(), playedMs, durationMs, mouth,
                    ),
                )
            }
        } finally {
            if (runtime.liveConversation.state.value.sentenceId == sentenceId) {
                runtime.liveConversation.handle(
                    dev.afina.core.speech.LiveVoiceEvent.TtsEnd(sentenceId, System.currentTimeMillis()),
                )
            }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun loadDiagnostics() {
        scope.launch {
            try {
                val d = api.diagnostics()
                adminText.text = d.toString().take(4000)
            } catch (e: Throwable) { adminText.text = "Диагностика: ${e.message}" }
        }
    }

    private fun loadMemory() {
        scope.launch {
            try {
                val r = api.memoryItems("personal")
                memoryText.text = if (r.items.isEmpty()) "Память пуста."
                else r.items.take(30).joinToString("\n") { "${it.id}\n[${it.type}/${it.status}] ${it.content}" }
            } catch (e: Throwable) { memoryText.text = "Память: ${e.message}" }
        }
    }

    private fun searchMemory() {
        val q = memorySearchField.text.toString().trim()
        if (q.isBlank()) return
        scope.launch {
            try {
                val r = api.searchMemory(q)
                memoryText.text = if (r.results.isEmpty()) "Ничего не найдено."
                else r.results.joinToString("\n") { "${it.item.id} ${"%.2f".format(it.score)} — ${it.item.content}" }
            } catch (e: Throwable) { memoryText.text = "Поиск: ${e.message}" }
        }
    }

    private fun addMemory() {
        val text = memoryFactField.text.toString().trim()
        if (text.isBlank()) return
        val type = if (text.contains("люблю", true) || text.contains("нравится", true)) "preference" else "fact"
        scope.launch {
            try {
                val item = api.addMemory(text, type)
                memoryText.text = "Сохранено: ${item.id}\n${item.content}"
                memoryFactField.text.clear()
            } catch (e: Throwable) { memoryText.text = "Запоминание: ${e.message}" }
        }
    }

    private fun deleteMemory() {
        val id = memoryIdField.text.toString().trim()
        if (id.isBlank()) return
        scope.launch {
            try {
                val r = api.deleteMemory(id)
                memoryText.text = "Удаление: $r"
                memoryIdField.text.clear()
            } catch (e: Throwable) { memoryText.text = "Удаление: ${e.message}" }
        }
    }

    private fun loadProfile() {
        scope.launch {
            try {
                val r = api.profileMemory()
                memoryText.text = if (r.attributes.isEmpty()) "Профиль пуст."
                else r.attributes.joinToString("\n") { "${it.key}: ${it.value} (${"%.2f".format(it.confidence)})" }
            } catch (e: Throwable) { memoryText.text = "Профиль: ${e.message}" }
        }
    }

    private fun loadProjects() {
        scope.launch {
            try {
                val r = api.projectsMemory()
                memoryText.text = if (r.projects.isEmpty()) "Проектов нет."
                else r.projects.joinToString("\n") { "${it.name}: ${it.goal} [${it.status}]" }
            } catch (e: Throwable) { memoryText.text = "Проекты: ${e.message}" }
        }
    }

    private fun exportMemory() {
        val password = memoryPasswordField.text.toString()
        if (password.length < 8) { toast("Пароль должен быть не короче 8 символов"); return }
        scope.launch {
            try {
                val r = api.exportMemory(password)
                val file = java.io.File(filesDir, "memory_backup.f5cb")
                file.writeBytes(Base64.getDecoder().decode(r.dataBase64))
                memoryText.text = "Экспорт: ${file.absolutePath}\n${r.sha256}\n${r.counts}"
            } catch (e: Throwable) { memoryText.text = "Экспорт: ${e.message}" }
        }
    }

    private fun importMemory() {
        val password = memoryPasswordField.text.toString()
        if (password.length < 8) { toast("Пароль должен быть не короче 8 символов"); return }
        val file = java.io.File(filesDir, "memory_backup.f5cb")
        if (!file.isFile) { toast("Файл memory_backup.f5cb не найден"); return }
        scope.launch {
            try {
                val b64 = Base64.getEncoder().encodeToString(file.readBytes())
                val r = api.importMemory(password, b64)
                memoryText.text = "Импорт: $r"
            } catch (e: Throwable) { memoryText.text = "Импорт: ${e.message}" }
        }
    }

    private fun setMemoryCloud(enabled: Boolean) {
        scope.launch {
            try {
                val r = api.updateMemoryPolicy("NORMAL", true, enabled, true)
                memoryText.text = "Политика памяти: $r"
            } catch (e: Throwable) { memoryText.text = "Политика: ${e.message}" }
        }
    }

    private fun loadPolicy() {
        scope.launch {
            try { adminText.text = api.policy().toString().take(4000) }
            catch (e: Throwable) { adminText.text = "Политика: ${e.message}" }
        }
    }

    private fun loadDevices() {
        scope.launch {
            try {
                adminText.text = api.devices().joinToString("\n") {
                    "${it.deviceId} • ${it.name} • ${it.role} • owner=${it.ownerUserId ?: "—"}"
                }
            } catch (e: Throwable) { adminText.text = "Устройства: ${e.message}" }
        }
    }

    private fun saveLlmProfile() {
        val id = llmProfileIdField.text.toString().trim().ifBlank { "profile-" + System.currentTimeMillis() }
        val name = llmNameField.text.toString().trim().ifBlank { id }
        val base = baseUrlField.text.toString().trim().ifBlank { "https://api.openai.com/v1" }
        val model = modelField.text.toString().trim().ifBlank { "gpt-4o-mini" }
        val key = keyField.text.toString().trim()
        val vendor = llmVendorField.text.toString().trim().ifBlank {
            when {
                base.contains("opencode.ai/inference/go") -> "opencode_go"
                base.contains("deepseek.com") -> "deepseek"
                base.contains("openrouter.ai") -> "openrouter"
                base.contains("generativelanguage.googleapis.com") -> "gemini"
                else -> "custom"
            }
        }
        val headers = llmHeadersField.text.toString().split(';').mapNotNull { part ->
            val i = part.indexOf(':')
            if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
        }.toMap()
        val profile = dev.afina.core.llm.LlmProviderConfig(
            id = id, name = name, type = "openai", vendor = vendor, baseUrl = base,
            model = model, apiKey = key, headers = headers,
            maxContextTokens = llmContextField.text.toString().toIntOrNull() ?: 32_000,
            maxOutputTokens = llmOutputField.text.toString().toIntOrNull() ?: 800,
            temperature = llmTemperatureField.text.toString().toDoubleOrNull() ?: 0.4,
            reasoningEffort = llmReasoningField.text.toString().trim(),
            enabled = true,
        )
        scope.launch {
            try {
                val cfg = if (llmProfileIdField.text.toString().trim().isBlank()) api.createLlmProfile(profile)
                else api.updateLlmProfile(id, profile)
                keyField.text.clear()
                adminText.text = "Профиль сохранён.\n$cfg"
                toast("Профиль сохранён")
            } catch (e: Throwable) { adminText.text = "LLM профиль: ${e.message}" }
        }
    }

    private fun loadLlmProfiles() {
        scope.launch {
            try {
                val cfg = api.llmConfig()
                val active = cfg["defaultProviderId"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                val providers = cfg["providers"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
                providersJson = providers
                profileIds = providers.mapNotNull { it["id"]?.let { id -> runCatching { id.jsonPrimitive.content }.getOrNull() } }
                val labels = providers.map { p ->
                    val id = p["id"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: "?"
                    val name = p["name"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: id
                    val model = p["model"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: ""
                    (if (id == active) "● " else "○ ") + "$name — $model [$id]"
                }
                llmProfileSpinner.adapter = ArrayAdapter(this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item, labels)
                adminText.text = "Активный: ${active ?: "—"}\n" + providers.joinToString("\n") { p ->
                    val id = p["id"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: "?"
                    val name = p["name"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: id
                    val model = p["model"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: ""
                    val key = p["apiKeyConfigured"]?.toString() ?: "false"
                    "$id • $name • $model • key=$key"
                }
            } catch (e: Throwable) { adminText.text = "LLM профили: ${e.message}" }
        }
    }

    private fun applySelectedProfile() {
        val id = profileIds.getOrNull(llmProfileSpinner.selectedItemPosition) ?: return
        val p = providersJson.firstOrNull {
            runCatching { it["id"]?.jsonPrimitive?.content }.getOrNull() == id
        } ?: return
        llmProfileIdField.setText(id)
        llmNameField.setText(runCatching { p["name"]?.jsonPrimitive?.content }.getOrNull() ?: "")
        baseUrlField.setText(runCatching { p["baseUrl"]?.jsonPrimitive?.content }.getOrNull() ?: "")
        modelField.setText(runCatching { p["model"]?.jsonPrimitive?.content }.getOrNull() ?: "")
        llmOutputField.setText(runCatching { p["maxOutputTokens"]?.jsonPrimitive?.content }.getOrNull() ?: "")
        llmTemperatureField.setText(runCatching { p["temperature"]?.jsonPrimitive?.content }.getOrNull() ?: "")
        llmReasoningField.setText(runCatching { p["reasoningEffort"]?.jsonPrimitive?.content }.getOrNull() ?: "")
    }

    private fun loadModelsForSelected() {
        val id = llmProfileIdField.text.toString().trim()
        if (id.isBlank()) { toast("Сначала выберите профиль"); return }
        scope.launch {
            try {
                val models = api.llmModels(id)
                llmModelSpinner.adapter = ArrayAdapter(this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item, models)
                adminText.text = "Модели $id: ${models.size}"
            } catch (e: Throwable) { adminText.text = "Модели: ${e.message}" }
        }
    }

    private fun showLlmTemplates() {
        scope.launch {
            try { adminText.text = api.llmTemplates().toString() }
            catch (e: Throwable) { adminText.text = "Шаблоны: ${e.message}" }
        }
    }

    private fun testLlmProfile() {
        val id = llmProfileIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID профиля"); return }
        scope.launch {
            try { adminText.text = api.testLlmProfile(id).toString() }
            catch (e: Throwable) { adminText.text = "Проверка LLM: ${e.message}" }
        }
    }

    private fun selectLlm() {
        val id = llmProfileIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID профиля"); return }
        scope.launch {
            try { adminText.text = api.selectLlmProfile(id).toString() }
            catch (e: Throwable) { adminText.text = "Активный профиль: ${e.message}" }
        }
    }

    private fun fallbackLlm() {
        val id = llmProfileIdField.text.toString().trim().ifBlank { null }
        scope.launch {
            try { adminText.text = api.selectLlmFallback(id).toString() }
            catch (e: Throwable) { adminText.text = "Резервный профиль: ${e.message}" }
        }
    }

    private fun duplicateLlm() {
        val id = llmProfileIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID профиля"); return }
        scope.launch {
            try { adminText.text = api.duplicateLlmProfile(id).toString() }
            catch (e: Throwable) { adminText.text = "Дублирование: ${e.message}" }
        }
    }

    private fun deleteLlm() {
        val id = llmProfileIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID профиля"); return }
        scope.launch {
            try { adminText.text = api.deleteLlmProfile(id).toString() }
            catch (e: Throwable) { adminText.text = "Удаление профиля: ${e.message}" }
        }
    }

    private fun assignLlmTask() {
        val task = llmTaskField.text.toString().trim()
        if (task.isBlank()) { toast("Укажите задачу"); return }
        val id = llmProfileIdField.text.toString().trim().ifBlank { null }
        scope.launch {
            try { adminText.text = api.assignLlmTask(task, id).toString() }
            catch (e: Throwable) { adminText.text = "Назначение: ${e.message}" }
        }
    }

    private fun listLlmModels() {
        val id = llmProfileIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID профиля"); return }
        scope.launch {
            try { adminText.text = api.llmModels(id).joinToString("\n") }
            catch (e: Throwable) { adminText.text = "Модели: ${e.message}" }
        }
    }

    private fun setMode(mode: String) {
        scope.launch {
            try {
                api.setAssistantMode(mode)
                toast("Режим: " + mode)
                adminText.text = "Режим помощника: " + mode
            } catch (e: Throwable) {
                adminText.text = "Режим: " + e.message
            }
        }
    }

    private fun llmUsage() {
        val id = llmProfileIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID профиля"); return }
        scope.launch {
            try { adminText.text = api.llmUsage(id).toString() }
            catch (e: Throwable) { adminText.text = "Использование: ${e.message}" }
        }
    }

    private fun loadWebProfiles() {
        scope.launch {
            try { adminText.text = api.webConfig().toString() }
            catch (e: Throwable) { adminText.text = "Поисковые профили: ${e.message}" }
        }
    }

    private fun saveWebProfile() {
        val id = webIdField.text.toString().trim().ifBlank { "search-" + System.currentTimeMillis() }
        val type = webTypeField.text.toString().trim().ifBlank { "searxng" }
        val base = webBaseField.text.toString().trim()
        val key = webKeyField.text.toString().trim()
        val profile = dev.afina.core.web.SearchProviderConfig(
            id = id, name = id, type = type, baseUrl = base, apiKey = key, enabled = true,
        )
        scope.launch {
            try {
                val cfg = if (webIdField.text.toString().trim().isBlank()) api.createWebProfile(profile)
                else api.updateWebProfile(id, profile)
                webKeyField.text.clear()
                adminText.text = "Поисковый профиль сохранён.\n$cfg"
            } catch (e: Throwable) { adminText.text = "Поисковый профиль: ${e.message}" }
        }
    }

    private fun testWebProfile() {
        val id = webIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID поискового профиля"); return }
        scope.launch {
            try { adminText.text = api.testWebProfile(id).toString() }
            catch (e: Throwable) { adminText.text = "Проверка поиска: ${e.message}" }
        }
    }

    private fun selectWebProfile() {
        val id = webIdField.text.toString().trim().ifBlank { null }
        scope.launch {
            try { adminText.text = api.selectWebProfile(id).toString() }
            catch (e: Throwable) { adminText.text = "Активный поиск: ${e.message}" }
        }
    }

    private fun deleteWebProfile() {
        val id = webIdField.text.toString().trim()
        if (id.isBlank()) { toast("Укажите ID поискового профиля"); return }
        scope.launch {
            try { adminText.text = api.deleteWebProfile(id).toString() }
            catch (e: Throwable) { adminText.text = "Удаление поиска: ${e.message}" }
        }
    }

    private fun runApi(success: String, block: suspend () -> JsonObject) {
        scope.launch {
            try { adminText.text = block().toString(); toast(success) }
            catch (e: Throwable) { adminText.text = e.message ?: "error" }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun pcm16Wav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        return header.array() + pcm
    }
}
