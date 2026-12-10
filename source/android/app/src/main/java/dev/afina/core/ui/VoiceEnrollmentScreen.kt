@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.afina.core.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.AssistantService
import dev.afina.core.app.LocalApi
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
fun VoiceEnrollmentScreen(runtime: AssistantRuntime, api: LocalApi, message: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val captureSource = wakeAudioSource(runtime.settings.getEnum("wake_source"))
    val capture = remember(captureSource) { VoiceCapture(context, captureSource) }

    fun stopWakeService() {
        runCatching {
            context.startService(
                Intent(context, AssistantService::class.java)
                    .setAction(AssistantService.ACTION_WAKE_STOP),
            )
        }
    }

    fun startWakeService() {
        if (!runtime.settings.getBool("wake_enabled")) return
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AssistantService::class.java)
                    .setAction(AssistantService.ACTION_WAKE_START),
            )
        }
    }

    // A second AudioRecord while wake is listening can be silenced by Android.
    // Stop wake for the whole voice screen so enrollment always gets real audio,
    // then restore it when the screen is left.
    LaunchedEffect(Unit) { stopWakeService() }
    DisposableEffect(Unit) {
        onDispose {
            capture.cancel()
            startWakeService()
        }
    }
    var consent by remember { mutableStateOf(false) }
    var phraseIndex by remember { mutableIntStateOf(0) }
    var saved by remember { mutableIntStateOf(0) }
    var modelCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var recording by remember { mutableStateOf(false) }
    var level by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var userId by remember { mutableStateOf<String?>(null) }
    val phrases = listOf(
        "Сегодня хорошая погода, и я хочу выпить чашку чая.",
        "Пожалуйста, напомни мне позвонить маме вечером.",
        "Мой любимый город — Казань, там очень красиво.",
        "Включи музыку потише и расскажи последние новости.",
    )
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) message("Без доступа к микрофону запись невозможна.")
    }
    LaunchedEffect(Unit) {
        userId = runCatching { api.me().userId }.getOrNull()
        runCatching { api.currentSpeakerTemplates() }.onSuccess { obj ->
            val models = obj["models"] as? JsonObject
            modelCounts = models?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 } ?: emptyMap()
            saved = modelCounts.values.maxOrNull() ?: 0
        }
    }
    LaunchedEffect(recording) {
        while (recording) { level = capture.level; kotlinx.coroutines.delay(100) }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Голос", style = MaterialTheme.typography.headlineMedium)
        Text("Голосовой образец помогает узнавать вас. Он не заменяет пароль для чувствительных действий.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(consent, { consent = it })
            Text("Я согласен на запись своего голоса для этого помощника.")
        }
        Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Column(Modifier.padding(16.dp)) {
                Text("Фраза ${phraseIndex + 1} из ${phrases.size}", style = MaterialTheme.typography.labelLarge)
                Text(phrases[phraseIndex], style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(progress = { level }, modifier = Modifier.fillMaxWidth())
                Text("Уровень микрофона: ${(level * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (recording) {
            Button(onClick = {
                recording = false
                val wav = capture.stop()
                if (wav == null) { error = "Запись слишком короткая."; return@Button }
                if (!consent) { error = "Нужно согласие на запись голоса."; return@Button }
                val uid = userId
                if (uid == null) { error = "Сначала войдите в аккаунт."; return@Button }
                busy = true
                scope.launch {
                    try {
                        val response = api.enrollSpeaker(uid, wav)
                        val models = response["models"] as? JsonObject
                        modelCounts = models?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 } ?: modelCounts
                        saved = modelCounts.values.maxOrNull() ?: 0
                        message("Голосовой образец сохранён. Всего шаблонов: $saved")
                        phraseIndex = (phraseIndex + 1) % phrases.size
                    } catch (e: Throwable) {
                        error = e.message ?: "Не удалось сохранить образец."
                    } finally { busy = false }
                }
            }, modifier = Modifier.fillMaxWidth()) { Text("Остановить и сохранить") }
            TextButton(onClick = { recording = false; capture.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("Отменить запись") }
        } else {
            Button(
                enabled = consent && !busy,
                onClick = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        mic.launch(Manifest.permission.RECORD_AUDIO); return@Button
                    }
                    if (capture.start()) { recording = true; error = null }
                    else error = "Микрофон недоступен."
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (busy) "Сохраняю…" else "Записать образец") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        Text(
            if (saved > 0) {
                "Сохранено образцов: $saved" + modelCounts.entries.joinToString(", ") { " ${it.key}=${it.value}" }
            } else {
                "Сохранённых образцов пока нет. Запишите 3–5 разных фраз."
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp),
            color = if (saved > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        TextButton(onClick = { phraseIndex = (phraseIndex + 1) % phrases.size }) { Text("Другая фраза") }
        if (saved > 0) {
            TextButton(onClick = { confirmDelete = true }) { Text("Удалить мои образцы") }
        }
        Text(
            "Если голос не узнаётся, удалите старые образцы и запишите 3–5 новых с текущим микрофоном.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text("Удалить образцы голоса?") },
                text = { Text("Будут удалены все ваши шаблоны для этого помощника. После этого запишите 3–5 фраз заново.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        busy = true
                        scope.launch {
                            runCatching { api.deleteMySpeakerTemplates() }
                                .onSuccess {
                                    saved = 0
                                    modelCounts = emptyMap()
                                    message("Образцы голоса удалены")
                                    error = null
                                }
                                .onFailure { error = it.message ?: "Не удалось удалить образцы" }
                            busy = false
                        }
                    }) { Text("Удалить") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) { Text("Отмена") }
                },
            )
        }
    }
}
