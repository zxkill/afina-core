package dev.afina.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.LocalApi
import dev.afina.core.i18n.AppLanguage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue

private data class ChatMessage(val fromUser: Boolean, val text: String, val time: Long = System.currentTimeMillis())

private data class PendingConfirmation(val id: String, val prompt: String)

@Composable
fun ChatScreen(
    runtime: AssistantRuntime,
    api: LocalApi,
    onRequestMic: () -> Unit,
    message: (String) -> Unit,
    initialDraft: String? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val messages = remember { mutableStateListOf<ChatMessage>() }
    val listState = rememberLazyListState()
    val capture = remember { VoiceCapture(context) }
    val audioQueue = remember { LinkedBlockingQueue<ByteArray>() }
    var input by remember(initialDraft) { mutableStateOf(initialDraft.orEmpty()) }
    var status by remember { mutableStateOf("Готов к общению") }
    var streaming by remember { mutableStateOf(false) }
    var voiceMode by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingConfirmation?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var audioReceived by remember { mutableStateOf(false) }
    var lastStreamIndex by remember { mutableIntStateOf(-1) }
    var llmLine by remember { mutableStateOf("Проверяю языковую модель…") }
    val sessionId = remember { mutableStateOf(runtime.tokens.get("session_id")) }

    suspend fun refreshLlmStatus() {
        llmLine = runCatching { llmSummary(api.llmStatus()) }
            .getOrElse { "Состояние модели недоступно" }
    }

    LaunchedEffect(Unit) { refreshLlmStatus() }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            while (true) {
                val bytes = audioQueue.take()
                playWavBlocking(bytes)
                if (audioQueue.isEmpty()) withContext(Dispatchers.Main) {
                    if (!streaming) status = "Готов к общению"
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            capture.cancel()
            stopPlayback()
            if (runtime.manualCaptureActive) {
                runtime.manualCaptureActive = false
                context.syncWake()
            }
        }
    }

    fun appendAssistant(piece: String) {
        if (lastStreamIndex < 0 || lastStreamIndex >= messages.size) return
        val old = messages[lastStreamIndex]
        messages[lastStreamIndex] = old.copy(text = old.text + piece)
    }

    fun markStopped() {
        val idx = lastStreamIndex
        if (idx in messages.indices && messages[idx].text.isBlank()) {
            messages[idx] = messages[idx].copy(text = "Ответ остановлен.")
        }
    }

    fun send(text: String) {
        if (text.isBlank() || streaming) return
        input = ""
        messages += ChatMessage(true, text)
        messages += ChatMessage(false, "")
        lastStreamIndex = messages.lastIndex
        streaming = true
        audioReceived = false
        status = "Думаю…"
        job = scope.launch {
            try {
                api.queryStream(text, voiceMode, sessionId.value) { ev ->
                    val type = ev["type"]?.jsonPrimitive?.content.orEmpty()
                    when (type) {
                        "stage" -> {
                            val label = ev["label"]?.jsonPrimitive?.content.orEmpty()
                            if (label.isNotBlank()) withContext(Dispatchers.Main) { status = label }
                        }
                        "trace" -> {
                            val model = ev["model"]?.jsonPrimitive?.content.orEmpty()
                            val provider = ev["provider"]?.jsonPrimitive?.content.orEmpty()
                            val reasoning = ev["reasoning"]?.jsonPrimitive?.content.orEmpty()
                            if (model.isNotBlank()) withContext(Dispatchers.Main) {
                                llmLine = "Модель: " + (provider.takeIf { it.isNotBlank() }?.let { "$it / " } ?: "") + model +
                                    if (reasoning.isNotBlank()) " • reasoning: $reasoning" else ""
                            }
                        }
                        "thinking_started" -> withContext(Dispatchers.Main) { status = "Анализирую запрос…" }
                        "tool_started" -> withContext(Dispatchers.Main) { status = "Выполняю инструмент…" }
                        "tool_completed" -> withContext(Dispatchers.Main) { status = "Обрабатываю результат…" }
                        "text_delta" -> {
                            val piece = ev["text"]?.jsonPrimitive?.content.orEmpty()
                            withContext(Dispatchers.Main) { appendAssistant(piece) }
                        }
                        "audio_chunk" -> {
                            val b64 = ev["audioWavBase64"]?.jsonPrimitive?.content.orEmpty()
                            if (b64.isNotBlank()) {
                                audioReceived = true
                                withContext(Dispatchers.Main) { status = "Озвучиваю…" }
                                runCatching { audioQueue.offer(Base64.getDecoder().decode(b64)) }
                            }
                        }
                        "confirmation_required" -> {
                            val id = ev["confirmationId"]?.jsonPrimitive?.content
                            val prompt = ev["prompt"]?.jsonPrimitive?.content ?: "Подтвердить действие?"
                            if (!id.isNullOrBlank()) withContext(Dispatchers.Main) {
                                pending = PendingConfirmation(id, prompt)
                                status = "Ожидает подтверждения"
                            }
                        }
                        "response_completed" -> {
                            val finalText = ev["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val displayText = (ev["displayText"] as? JsonPrimitive)?.contentOrNull
                            val sid = ev["sessionId"]?.jsonPrimitive?.contentOrNull
                            withContext(Dispatchers.Main) {
                                if (lastStreamIndex in messages.indices) {
                                    val shown = displayText?.takeIf { it.isNotBlank() } ?: finalText
                                    if (shown.isNotBlank()) {
                                        // The final result is authoritative; an agent may
                                        // have streamed a short preamble before a tool call.
                                        messages[lastStreamIndex] = ChatMessage(false, shown)
                                    }
                                }
                                if (!sid.isNullOrBlank()) {
                                    sessionId.value = sid
                                    runtime.tokens.put("session_id", sid)
                                }
                                status = if (audioReceived) "Озвучиваю ответ…" else "Готов к общению"
                                streaming = false
                                refreshLlmStatus()
                            }
                        }
                        "request_failed" -> {
                            withContext(Dispatchers.Main) {
                                appendAssistant("Не удалось получить ответ. Попробуйте ещё раз.")
                                status = "Ошибка подключения"
                                streaming = false
                                refreshLlmStatus()
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                withContext(Dispatchers.Main) {
                    markStopped()
                    status = "Остановлено"
                    streaming = false
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    appendAssistant(friendlyError(e))
                    status = "Ошибка подключения"
                    streaming = false
                    refreshLlmStatus()
                }
            }
        }
    }

    fun toggleVoice() {
        if (capture.recording) {
            val wav = capture.stop()
            runtime.manualCaptureActive = false
            context.syncWake()
            if (wav == null) { message("Запись слишком короткая. Попробуйте ещё раз."); return }
            status = "Распознаю речь…"
            scope.launch {
                try {
                    val result = api.transcribe(wav, identify = false)
                    val transcript = result["transcript"]?.jsonPrimitive?.content.orEmpty()
                    if (transcript.isBlank()) {
                        status = "Не расслышала"
                        message("Не удалось распознать речь. Попробуйте ещё раз.")
                    } else {
                        status = "Готовлю ответ…"
                        send(transcript)
                    }
                } catch (e: Throwable) {
                    status = "Ошибка голоса"
                    message(e.message ?: "Не удалось распознать речь")
                }
            }
        } else {
            if (!capture.hasPermission()) { onRequestMic(); message("Разрешите доступ к микрофону."); return }
            if (runtime.manualCaptureActive) return
            runtime.manualCaptureActive = true
            context.stopWake()
            scope.launch {
                kotlinx.coroutines.withTimeoutOrNull(1_000) {
                    runtime.wakeState.first { it.state == dev.afina.core.wake.WakeState.OFF }
                }
                if (capture.start()) {
                    while (capture.recording) {
                        status = "${AppLanguage.t("Слушаю", "Listening")}… ${(capture.level * 100).toInt()}%"
                        delay(120)
                    }
                } else {
                    runtime.manualCaptureActive = false
                    context.syncWake()
                    message("Микрофон недоступен.")
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AssistChip(onClick = {}, label = { Text(status) })
            Spacer(Modifier.weight(1f))
            if (streaming) {
                TextButton(onClick = {
                    job?.cancel()
                    stopPlayback()
                    markStopped()
                    streaming = false
                    status = "Остановлено"
                }) { Text("Остановить") }
            }
        }
        Text(
            llmLine,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            items(messages) { m -> MessageBubble(m) }
        }
        if (messages.isEmpty() && !initialDraft.isNullOrBlank()) {
            Text(
                "Текст подставлен в поле ввода. Проверьте его и отправьте вручную.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Сообщение…") },
                maxLines = 4,
                enabled = !streaming,
            )
            Spacer(Modifier.width(6.dp))
            FilledIconButton(
                onClick = { send(input) },
                enabled = input.isNotBlank() && !streaming,
            ) { Icon(Icons.Default.Send, contentDescription = "Отправить") }
            Spacer(Modifier.width(6.dp))
            FilledTonalIconButton(
                onClick = { toggleVoice() },
                enabled = !streaming || capture.recording,
            ) { Icon(if (capture.recording) Icons.Default.Close else Icons.Default.PlayArrow, contentDescription = "Голос") }
        }
        Text(
            "${AppLanguage.t("Голосовой ответ", "Spoken replies")}: " +
                if (voiceMode) AppLanguage.t("включён", "on") else AppLanguage.t("выключен", "off"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        TextButton(onClick = { voiceMode = !voiceMode }) {
            Text(if (voiceMode) "Выключить озвучку" else "Включить озвучку")
        }
    }

    pending?.let { p ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Подтвердите действие") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(p.prompt)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch {
                        try {
                            val r = api.confirm(p.id, true)
                            messages += ChatMessage(false, r.displayText ?: r.text.orEmpty())
                            pending = r.confirmationId?.let { PendingConfirmation(it, r.confirmationPrompt ?: r.text.orEmpty()) }
                            status = if (pending == null) "Готов к общению" else "Ожидает подтверждения"
                        } catch (e: Throwable) { message(e.message ?: "Ошибка подтверждения") }
                    }
                }) { Text("Подтвердить") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch {
                        try {
                            val r = api.confirm(p.id, false)
                            messages += ChatMessage(false, r.text ?: "Действие отменено.")
                        } catch (_: Throwable) {}
                    }
                }) { Text("Отменить") }
            },
        )
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.fromUser) Arrangement.End else Arrangement.Start,
    ) {
        Card(
            shape = RoundedCornerShape(
                topStart = 18.dp, topEnd = 18.dp,
                bottomStart = if (message.fromUser) 18.dp else 4.dp,
                bottomEnd = if (message.fromUser) 4.dp else 18.dp,
            ),
            colors = CardDefaults.cardColors(
                containerColor = if (message.fromUser) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            MarkdownText(
                text = message.text.ifBlank { "…" },
                color = if (message.fromUser) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}
