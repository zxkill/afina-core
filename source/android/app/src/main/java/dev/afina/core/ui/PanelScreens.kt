@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.afina.core.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.LocalApi
import dev.afina.core.i18n.AppLanguage
import dev.afina.core.model.IntegrationDto
import dev.afina.core.model.IntegrationHealthDto
import dev.afina.core.model.ServerFailureDto
import dev.afina.core.model.ServerIssueDto
import dev.afina.core.model.ServerOverviewResponse
import dev.afina.core.observability.RequestTrace
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val PanelWarn = Color(0xFFC9A45E)
private val PanelOk = Color(0xFF4FBF8C)
private val PanelError = Color(0xFFD97A6E)

// --------------------------------------------------------------------- helpers

@Composable
private fun panelOkColor() = MaterialTheme.colorScheme.primary

@Composable
private fun HealthDot(color: Color, size: Int = 9) {
    Box(
        Modifier
            .size(size.dp)
            .background(color, RoundedCornerShape(50)),
    )
}

@Composable
private fun PanelPill(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = RoundedCornerShape(50),
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
    }
}

@Composable
private fun PanelCard(
    title: String? = null,
    subtitle: String? = null,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleMedium)
                        if (subtitle != null) {
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (action != null && onAction != null) {
                        TextButton(onClick = onAction) { Text(action) }
                    }
                }
            }
            content()
        }
    }
}

@Composable
private fun PanelLink(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.Default.KeyboardArrowRight, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun formatPanelTime(epochMs: Long): String = runCatching {
    SimpleDateFormat("d MMM, HH:mm:ss", AppLanguage.locale()).format(Date(epochMs))
}.getOrDefault("—")

private fun formatPanelUptime(seconds: Long): String {
    val d = seconds / 86_400
    val h = (seconds % 86_400) / 3_600
    val m = (seconds % 3_600) / 60
    return when {
        d > 0 -> "${d}д ${h}ч"
        h > 0 -> "${h}ч ${m}м"
        else -> "${m}м"
    }
}

private fun formatPanelMs(ms: Long): String = when {
    ms <= 0 -> "—"
    ms < 1_000 -> "$ms мс"
    else -> String.format(Locale.US, "%.1f с", ms / 1000.0)
}

private fun panelYesNo(value: String?): String = when (value?.lowercase()) {
    "true" -> "готово"
    "false" -> "не готово"
    else -> "—"
}

private fun isPanelTrue(value: String?): Boolean = value.equals("true", ignoreCase = true)

private fun anonymizedId(id: String?): String {
    if (id.isNullOrBlank()) return "—"
    val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
    return "id-" + digest.take(4).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

private fun stageLabel(name: String): String = when (name) {
    "accepted" -> "Принято"
    "route" -> "Маршрут"
    "transcribed" -> "Распознавание"
    "generating" -> "Ответ модели"
    "answer" -> "Ответ получен"
    "first_audio" -> "Первый звук"
    "tool" -> "Инструмент"
    "tool_done" -> "Инструмент готов"
    "confirmation" -> "Подтверждение"
    "speaking" -> "Синтез речи"
    "tts" -> "Синтез речи"
    "playback" -> "Воспроизведение"
    "done" -> "Готово"
    else -> name.ifBlank { "Этап" }
}

private fun traceTitle(trace: RequestTrace): String = when {
    trace.route == "time_now" -> "Время"
    trace.route == "weather_now" -> "Погода"
    trace.route == "llm_fallback" -> "Диалог"
    trace.route.startsWith("device") -> "Устройство"
    trace.route.startsWith("email") || trace.route.contains("mail") -> "Почта"
    trace.route.isNotBlank() -> trace.route
    trace.model.isNotBlank() -> trace.model
    else -> "Команда"
}

private fun llmPanelLabel(state: String): String = when (state) {
    "available" -> "готова"
    "unavailable" -> "нет связи"
    "quota_exceeded" -> "лимит"
    "not_configured" -> "не настроена"
    "offline" -> "офлайн"
    "test" -> "тест"
    else -> "не проверена"
}

private fun moduleStatusLabel(status: String): String = when (status) {
    "connected" -> "Готов"
    "disabled" -> "Отключён"
    "error" -> "Ошибка"
    else -> status.ifBlank { "Неизвестно" }
}

private fun statusLabel(status: String): String = when (status) {
    "ok" -> "Готово"
    "running" -> "Выполняется"
    "needs_confirmation" -> "Нужно подтверждение"
    "denied" -> "Запрещено"
    "cancelled" -> "Отменено"
    "error" -> "Ошибка"
    else -> status.ifBlank { "Неизвестно" }
}

@Composable
private fun statusColor(status: String): Color = when (status) {
    "ok" -> MaterialTheme.colorScheme.primary
    "error" -> MaterialTheme.colorScheme.error
    "running" -> PanelWarn
    "needs_confirmation" -> PanelWarn
    "denied" -> MaterialTheme.colorScheme.error
    "cancelled" -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun JsonObject.panelString(key: String): String =
    get(key)?.jsonPrimitive?.contentOrNull.orEmpty()

private fun issueColor(issue: ServerIssueDto): Color =
    if (issue.severity == "error") PanelError else PanelWarn

// --------------------------------------------------------------------- pin

@Composable
fun PinPromptDialog(runtime: AssistantRuntime) {
    val pinPrompt by runtime.pinPrompt.collectAsState()
    pinPrompt?.let { prompt ->
        var pin by remember(prompt.id) { mutableStateOf("") }
        var left by remember(prompt.id) {
            mutableLongStateOf(
                if (prompt.expiresAt > 0) {
                    ((prompt.expiresAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                } else {
                    0
                },
            )
        }
        LaunchedEffect(prompt.id, prompt.expiresAt) {
            while (left > 0) {
                kotlinx.coroutines.delay(1_000)
                left = ((prompt.expiresAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            }
        }
        AlertDialog(
            onDismissRequest = { runtime.cancelPin() },
            title = { Text(prompt.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${AppLanguage.t("Команда", "Command")}: ${prompt.command}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Введите PIN владельца на экране. Голосом PIN не принимается.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (prompt.expiresAt > 0) {
                        Text(
                            if (left > 0) "Запрос действует ещё $left с." else "Запрос истекает.",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (left > 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                    }
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { value -> pin = value.filter { it.isDigit() }.take(12) },
                        label = { Text("PIN") },
                        singleLine = true,
                        enabled = !prompt.verifying,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.NumberPassword,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (pin.length >= 4 && !prompt.verifying) runtime.submitPin(pin)
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (prompt.verifying) LinearProgressIndicator(Modifier.fillMaxWidth())
                    prompt.error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { runtime.submitPin(pin) },
                    enabled = pin.length >= 4 && !prompt.verifying,
                ) { Text("Подтвердить") }
            },
            dismissButton = {
                TextButton(onClick = { runtime.cancelPin() }) { Text("Отмена") }
            },
        )
    }
}

// ------------------------------------------------------------------ overview

@Composable
fun OverviewScreen(
    runtime: AssistantRuntime,
    api: LocalApi,
    onOpenPage: (String) -> Unit,
    onOpenDevices: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenCommand: (String) -> Unit,
) {
    var overview by remember { mutableStateOf<ServerOverviewResponse?>(null) }
    var traces by remember { mutableStateOf<List<RequestTrace>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val wake by runtime.wakeState.collectAsState()

    LaunchedEffect(refresh) {
        loading = true
        error = null
        try {
            coroutineScope {
                val o = async { api.serverOverview() }
                val t = async { api.adminTraces(5) }
                overview = o.await()
                traces = t.await()
            }
        } catch (e: Throwable) {
            error = friendlyError(e)
        } finally {
            loading = false
        }
    }

    val o = overview
    if (o == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (loading) CircularProgressIndicator()
            else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error ?: "Нет данных о сервере")
                Spacer(Modifier.height(12.dp))
                Button(onClick = { refresh++ }) { Text("Повторить") }
            }
        }
        return
    }

    val healthColor = when (o.health) {
        "ok" -> MaterialTheme.colorScheme.primary
        "error" -> MaterialTheme.colorScheme.error
        else -> PanelWarn
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HealthDot(healthColor, 14)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(o.stateLabel, style = MaterialTheme.typography.headlineMedium)
                        Text(
                            "${o.version} · ${formatPanelUptime(o.uptimeS)} · ${o.address}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    IconButton(onClick = { refresh++ }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Обновить")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onOpenPage("chat") }) { Text("Проверка команды") }
                    OutlinedButton(onClick = onOpenDevices) { Text("Подключить") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("${AppLanguage.t("Очередь", "Queue")} ${o.queueDepth}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${AppLanguage.t("Схема БД", "DB schema")} v${o.schemaVersion}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (o.batteryLevel >= 0) {
                        Text(
                            "${AppLanguage.t("Батарея", "Battery")} ${o.batteryLevel}%${if (o.batteryTempC > 0) " · ${o.batteryTempC}°C" else ""}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        SpeechSetupCard(runtime)
        val updateState by runtime.updates.state.collectAsState()
        val updateLabel = (updateState as? dev.afina.core.setup.UpdateState.Available)?.release?.versionName
        PanelCard("Обновления", updateLabel?.let { "Доступна $it" } ?: "", "Открыть", { onOpenPage("updates") }) {
            Text("GitHub Releases")
        }

        if (o.issues.isNotEmpty()) {
            PanelCard("Что требует внимания", "${o.issues.size}") {
                o.issues.take(5).forEach { issue ->
                    Row(verticalAlignment = Alignment.Top) {
                        HealthDot(issueColor(issue), 8)
                        Spacer(Modifier.width(9.dp))
                        Column(Modifier.weight(1f)) {
                            Text(issue.title, style = MaterialTheme.typography.bodyMedium)
                            if (issue.detail.isNotBlank()) {
                                Text(
                                    issue.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (issue.action.isNotBlank()) {
                            TextButton(onClick = { onOpenPage(issue.action) }) { Text("Исправить") }
                        }
                    }
                }
                if (o.issues.size > 5) {
                    Text("Ещё ${o.issues.size - 5}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        o.lastFailure?.let { failure ->
            LastFailureCard(failure, onOpenJournal = onOpenJournal, onOpenPage = onOpenPage)
        }

        PanelCard("Речь", AppLanguage.translate(panelYesNo(o.speech["ttsLoaded"])), "Настроить", { onOpenPage("speech") }) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PanelPill("ASR ${AppLanguage.translate(panelYesNo(o.speech["asrLoaded"]))}",
                    if (isPanelTrue(o.speech["asrLoaded"])) panelOkColor() else PanelError)
                PanelPill("TTS ${AppLanguage.translate(panelYesNo(o.speech["ttsLoaded"]))}",
                    if (isPanelTrue(o.speech["ttsLoaded"])) panelOkColor() else PanelError)
                PanelPill("${AppLanguage.t("Голос", "Voice")} ${AppLanguage.translate(panelYesNo(o.speech["speakerLoaded"]))}",
                    if (isPanelTrue(o.speech["speakerLoaded"])) panelOkColor() else PanelWarn)
            }
            Text(
                listOfNotNull(
                    o.speech["engine"]?.takeIf { it.isNotBlank() }?.let { "${AppLanguage.t("движок", "engine")} $it" },
                    o.speech["model"]?.takeIf { it.isNotBlank() }?.let { "${AppLanguage.t("модель", "model")} $it" },
                    o.speech["voice"]?.takeIf { it.isNotBlank() }?.let { "${AppLanguage.t("голос", "voice")} $it" },
                    o.speech["sampleRate"]?.takeIf { it.isNotBlank() }?.let { "$it ${AppLanguage.t("Гц", "Hz")}" },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val speechError = o.speech["error"].orEmpty()
            if (speechError.isNotBlank()) {
                Text(speechError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        // Make the card header action clickable by wiring it through a wrapper.
        // (PanelCard's action callback is optional and already used above.)

        PanelCard("Афина", if (isPanelTrue(o.wake["enabled"])) "включена" else "выключена", "Настроить", { onOpenPage("wake") }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HealthDot(
                    when {
                        !isPanelTrue(o.wake["enabled"]) -> MaterialTheme.colorScheme.onSurfaceVariant
                        wake.state.name == "ERROR" -> PanelError
                        wake.listening -> PanelOk
                        else -> PanelWarn
                    },
                    8,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        !isPanelTrue(o.wake["enabled"]) -> "Активация выключена"
                        wake.state.name == "ERROR" -> "Ошибка: ${wake.lastError.ifBlank { "проверьте настройки" }}"
                        wake.listening -> "Слушает: «Афина»"
                        else -> "Состояние: ${wake.state.name}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                "Источник ${o.wake["source"].orEmpty().ifBlank { "—" }} · " +
                    "срабатываний ${o.wake["triggers"].orEmpty().ifBlank { "0" }} · " +
                    "ошибок ${o.wake["errors"].orEmpty().ifBlank { "0" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        PanelCard("Модель", llmPanelLabel(o.llm["state"].orEmpty()), "Настроить", { onOpenPage("llm") }) {
            Text(
                listOfNotNull(
                    o.llm["provider"]?.takeIf { it.isNotBlank() },
                    o.llm["model"]?.takeIf { it.isNotBlank() },
                    o.llm["mode"]?.takeIf { it.isNotBlank() },
                ).joinToString(" · ").ifBlank { "Провайдер не выбран" },
                style = MaterialTheme.typography.bodyMedium,
            )
            val spend = o.llm["spendToday"].orEmpty()
            if (spend.isNotBlank() && spend != "0.0") {
                Text("Сегодня: \$$spend", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val llmError = o.llm["lastError"].orEmpty()
            if (llmError.isNotBlank()) {
                Text(llmError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }

        PanelCard("Подключения", "${o.devicesConnected} ${AppLanguage.t("на связи", "connected")}", "Устройства", onOpenDevices) {
            if (o.connections.isEmpty()) {
                Text("Нет сопряжённых устройств", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            o.connections.take(4).forEach { device ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HealthDot(if (device.online) panelOkColor() else MaterialTheme.colorScheme.onSurfaceVariant, 7)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(device.name.ifBlank { device.deviceId }, style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                device.role.lowercase(),
                                device.lastSeen?.let { formatPanelTime(it) },
                                if (device.tools > 0) "${device.tools} инстр." else null,
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (device.online) PanelPill("на связи", panelOkColor())
                }
            }
        }

        PanelCard("Последние команды", "${traces.size}", "Журнал", onOpenJournal) {
            if (traces.isEmpty()) {
                Text("Команд пока нет", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            traces.forEach { trace ->
                Row(
                    Modifier.fillMaxWidth().clickable { onOpenCommand(trace.requestId) }.padding(vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HealthDot(statusColor(trace.status), 7)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(traceTitle(trace), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${formatPanelTime(trace.createdAt)} · ${statusLabel(trace.status)} · ${formatPanelMs(trace.totalMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(Icons.Default.KeyboardArrowRight, contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun LastFailureCard(
    failure: ServerFailureDto,
    onOpenJournal: () -> Unit,
    onOpenPage: (String) -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Последний сбой", style = MaterialTheme.typography.titleMedium)
            Text(
                "${failure.at.ifBlank { "—" }} · ${failure.event.ifBlank { "error" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (failure.message.isNotBlank()) {
                Text(failure.message, style = MaterialTheme.typography.bodyMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onOpenJournal) { Text("Открыть журнал") }
                if (failure.action.isNotBlank()) {
                    TextButton(onClick = { onOpenPage(failure.action) }) { Text("Открыть") }
                }
            }
        }
    }
}

// ------------------------------------------------------------------- journal

@Composable
fun JournalScreen(
    api: LocalApi,
    message: (String) -> Unit,
    selectedId: String?,
    onSelect: (String?) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var traces by remember { mutableStateOf<List<RequestTrace>>(emptyList()) }
    var deviceNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var filter by remember { mutableStateOf("") }
    var deviceFilter by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(refresh) {
        loading = true
        error = null
        try {
            coroutineScope {
                val t = async { api.adminTraces(200) }
                val s = async { runCatching { api.serverOverview() }.getOrNull() }
                traces = t.await()
                deviceNames = s.await()?.connections?.associate { it.deviceId to it.name }.orEmpty()
            }
        } catch (e: Throwable) {
            error = friendlyError(e)
        } finally {
            loading = false
        }
    }

    val devices = traces.mapNotNull { it.deviceId }.distinct()
    val filtered = traces.filter { trace ->
        val matchesDevice = deviceFilter == null || trace.deviceId == deviceFilter
        val needle = filter.trim()
        val matchesText = needle.isBlank() ||
            traceTitle(trace).contains(needle, ignoreCase = true) ||
            trace.route.contains(needle, ignoreCase = true) ||
            trace.model.contains(needle, ignoreCase = true) ||
            trace.provider.contains(needle, ignoreCase = true) ||
            trace.attempts.any { it.contains(needle, ignoreCase = true) } ||
            trace.status.contains(needle, ignoreCase = true) ||
            trace.stages.any { it.name.contains(needle, ignoreCase = true) } ||
            (trace.error?.contains(needle, ignoreCase = true) == true)
        matchesDevice && matchesText
    }

    fun copyDiagnostics() {
        val text = buildString {
            appendLine("Афина — обезличенная диагностика")
            appendLine("Время: ${formatPanelTime(System.currentTimeMillis())}")
            appendLine("${AppLanguage.t("Событий", "Events")}: ${filtered.size}")
            filtered.take(50).forEach { trace ->
                appendLine()
                appendLine("[${formatPanelTime(trace.createdAt)}] ${statusLabel(trace.status)} · ${traceTitle(trace)}")
                appendLine("origin=${trace.origin} route=${trace.route} provider=${trace.provider} model=${trace.model} totalMs=${trace.totalMs}")
                trace.attempts.takeIf { it.isNotEmpty() }?.let { appendLine("attempts=${it.joinToString("; ")}") }
                appendLine("stages=${trace.stages.joinToString(", ") { "${it.name}+${it.ms}ms" }}")
                appendLine("tools=${trace.toolsCalled.joinToString(",")} refusals=${trace.refusals.joinToString(",")}")
                trace.error?.takeIf { it.isNotBlank() }?.let { appendLine("error=$it") }
            }
        }
        clipboard.setText(AnnotatedString(text))
        message("Обезличенная диагностика скопирована")
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 620.dp
        if (wide) {
            LaunchedEffect(wide, filtered.size) {
                if (selectedId == null && filtered.isNotEmpty()) onSelect(filtered.first().requestId)
            }
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.weight(0.46f).fillMaxHeight()) {
                    JournalListHeader(
                        filter = filter,
                        onFilter = { filter = it },
                        devices = devices,
                        deviceNames = deviceNames,
                        deviceFilter = deviceFilter,
                        onDeviceFilter = { deviceFilter = it },
                        loading = loading,
                        onRefresh = { refresh++ },
                        onCopy = ::copyDiagnostics,
                    )
                    JournalList(
                        traces = filtered,
                        selectedId = selectedId,
                        deviceNames = deviceNames,
                        onSelect = { onSelect(it) },
                        error = error,
                    )
                }
                VerticalDivider(Modifier.fillMaxHeight())
                Box(Modifier.weight(0.54f).fillMaxHeight()) {
                    val trace = filtered.firstOrNull { it.requestId == selectedId }
                    if (trace != null) {
                        CommandCard(
                            trace = trace,
                            deviceName = trace.deviceId?.let { deviceNames[it] },
                            onBack = null,
                            onCopy = {
                                clipboard.setText(AnnotatedString(anonymizedTrace(trace)))
                                message("Карточка команды скопирована")
                            },
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                "Выберите команду в списке",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        } else if (selectedId != null) {
            val trace = traces.firstOrNull { it.requestId == selectedId }
            BackHandler(enabled = true) { onSelect(null) }
            if (trace != null) {
                CommandCard(
                    trace = trace,
                    deviceName = trace.deviceId?.let { deviceNames[it] },
                    onBack = { onSelect(null) },
                    onCopy = {
                        clipboard.setText(AnnotatedString(anonymizedTrace(trace)))
                        message("Карточка команды скопирована")
                    },
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = { onSelect(null) }) { Text("Назад к журналу") }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                JournalListHeader(
                    filter = filter,
                    onFilter = { filter = it },
                    devices = devices,
                    deviceNames = deviceNames,
                    deviceFilter = deviceFilter,
                    onDeviceFilter = { deviceFilter = it },
                    loading = loading,
                    onRefresh = { refresh++ },
                    onCopy = ::copyDiagnostics,
                )
                JournalList(
                    traces = filtered,
                    selectedId = selectedId,
                    deviceNames = deviceNames,
                    onSelect = { onSelect(it) },
                    error = error,
                )
            }
        }
    }
}

@Composable
private fun JournalListHeader(
    filter: String,
    onFilter: (String) -> Unit,
    devices: List<String>,
    deviceNames: Map<String, String>,
    deviceFilter: String?,
    onDeviceFilter: (String?) -> Unit,
    loading: Boolean,
    onRefresh: () -> Unit,
    onCopy: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = filter,
                onValueChange = onFilter,
                modifier = Modifier.weight(1f),
                label = { Text("Поиск по журналу") },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            )
            IconButton(onClick = onRefresh) {
                Icon(Icons.Default.Refresh, contentDescription = "Обновить")
            }
            IconButton(onClick = onCopy) {
                Icon(Icons.Default.Share, contentDescription = "Копировать диагностику")
            }
        }
        if (devices.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = deviceFilter == null,
                    onClick = { onDeviceFilter(null) },
                    label = { Text("Все устройства") },
                )
                devices.forEach { id ->
                    FilterChip(
                        selected = deviceFilter == id,
                        onClick = { onDeviceFilter(if (deviceFilter == id) null else id) },
                        label = { Text(deviceNames[id]?.ifBlank { null } ?: id.take(8)) },
                    )
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
    }
}

@Composable
private fun JournalList(
    traces: List<RequestTrace>,
    selectedId: String?,
    deviceNames: Map<String, String>,
    onSelect: (String) -> Unit,
    error: String?,
) {
    if (error != null) {
        Text(error, Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.error)
    }
    if (traces.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Записей нет", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(traces, key = { it.requestId }) { trace ->
            val selected = trace.requestId == selectedId
            Card(
                Modifier.fillMaxWidth().clickable { onSelect(trace.requestId) },
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surface,
                ),
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    HealthDot(statusColor(trace.status), 8)
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(traceTitle(trace), style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(formatPanelMs(trace.totalMs), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            buildString {
                                append(formatPanelTime(trace.createdAt))
                                append(" · ")
                                append(statusLabel(trace.status))
                                if (trace.origin == "wake" || trace.origin == "http_voice") append(" · голос")
                                trace.deviceId?.let { append(" · ").append(deviceNames[it] ?: it.take(8)) }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CommandCard(
    trace: RequestTrace,
    deviceName: String?,
    onBack: (() -> Unit)?,
    onCopy: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Назад")
                }
            }
            Column(Modifier.weight(1f)) {
                Text(traceTitle(trace), style = MaterialTheme.typography.headlineSmall)
                Text(
                    "${formatPanelTime(trace.createdAt)} · ${trace.requestId.take(8)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            PanelPill(statusLabel(trace.status), statusColor(trace.status))
        }

        PanelCard("Итог") {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                MetricBlock("Время", formatPanelMs(trace.totalMs))
                MetricBlock("Токены", "${trace.tokensIn} → ${trace.tokensOut}")
                MetricBlock("Этапы", trace.stages.size.toString())
            }
            Text(
                listOfNotNull(
                    trace.origin.takeIf { it.isNotBlank() }?.let {
                        when (it) {
                            "wake" -> "голос · Афина"
                            "http_voice" -> "голос · клиент"
                            "http_stream" -> "текст · поток"
                            else -> it
                        }
                    },
                    trace.route.takeIf { it.isNotBlank() }?.let { "маршрут $it" },
                    trace.provider.takeIf { it.isNotBlank() },
                    trace.model.takeIf { it.isNotBlank() },
                    deviceName ?: trace.deviceId?.let { anonymizedId(it) },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (trace.reasoning.isNotBlank()) {
                Text("Reasoning: ${trace.reasoning}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (trace.attempts.isNotEmpty()) {
            PanelCard("Провайдеры") {
                trace.attempts.forEach { attempt ->
                    Text("• $attempt", style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace)
                }
            }
        }

        PanelCard("Этапы команды") {
            var previous = 0L
            trace.stages.forEach { stage ->
                val delta = (stage.ms - previous).coerceAtLeast(0)
                previous = stage.ms
                Row(verticalAlignment = Alignment.Top) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        HealthDot(
                            if (stage.name == "done") statusColor(trace.status)
                            else MaterialTheme.colorScheme.primary,
                            7,
                        )
                        if (stage != trace.stages.last()) {
                            Box(
                                Modifier
                                    .width(1.dp)
                                    .height(22.dp)
                                    .background(MaterialTheme.colorScheme.outlineVariant),
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stageLabel(stage.name), style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.weight(1f))
                            Text("+${delta} мс", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            "нарастающим итогом ${if (stage.ms > 0) formatPanelMs(stage.ms) else "0 мс"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (stage.detail.isNotBlank()) {
                            Text(stage.detail, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }

        if (trace.toolsCalled.isNotEmpty()) {
            PanelCard("Инструменты") {
                Row(Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    trace.toolsCalled.forEach { tool -> PanelPill(tool, MaterialTheme.colorScheme.primary) }
                }
            }
        }

        if (trace.refusals.isNotEmpty()) {
            PanelCard("Отказы и ограничения") {
                trace.refusals.forEach { refusal ->
                    Text("• $refusal", style = MaterialTheme.typography.bodySmall, color = PanelWarn)
                }
            }
        }

        trace.error?.takeIf { it.isNotBlank() }?.let { err ->
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text("Причина сбоя", style = MaterialTheme.typography.titleSmall)
                    Text(err, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onCopy) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Скопировать диагностику")
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun MetricBlock(title: String, value: String) {
    Column {
        Text(title, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
    }
}

private fun anonymizedTrace(trace: RequestTrace): String = buildString {
    appendLine("Афина — карточка команды")
    appendLine("requestId: ${trace.requestId}")
    appendLine("time: ${formatPanelTime(trace.createdAt)}")
    appendLine("origin: ${trace.origin}")
    appendLine("route: ${trace.route}")
    appendLine("provider: ${trace.provider}")
    appendLine("model: ${trace.model}")
    appendLine("attempts: ${trace.attempts.joinToString("; ")}")
    appendLine("reasoning: ${trace.reasoning}")
    appendLine("status: ${trace.status}")
    appendLine("totalMs: ${trace.totalMs}")
    appendLine("tokens: ${trace.tokensIn} -> ${trace.tokensOut}")
    appendLine("user: ${anonymizedId(trace.userId)}")
    appendLine("device: ${anonymizedId(trace.deviceId)}")
    appendLine("stages:")
    trace.stages.forEach { appendLine("  ${it.name} +${it.ms}ms ${it.detail}") }
    appendLine("tools: ${trace.toolsCalled.joinToString(", ")}")
    appendLine("refusals: ${trace.refusals.joinToString(", ")}")
    trace.error?.takeIf { it.isNotBlank() }?.let { appendLine("error: $it") }
}

// --------------------------------------------------------------- capabilities

@Composable
fun CapabilitiesScreen(
    api: LocalApi,
    onOpenPage: (String) -> Unit,
    message: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var overview by remember { mutableStateOf<ServerOverviewResponse?>(null) }
    var integrations by remember { mutableStateOf<List<IntegrationDto>>(emptyList()) }
    var health by remember { mutableStateOf<Map<String, IntegrationHealthDto>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }

    suspend fun reload() {
        coroutineScope {
            val o = async { api.serverOverview() }
            val i = async { api.integrations() }
            overview = o.await()
            integrations = i.await()
        }
    }

    LaunchedEffect(refresh) {
        loading = true
        error = null
        try { reload() } catch (e: Throwable) { error = friendlyError(e) } finally { loading = false }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Возможности", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Афина, модели, интеграции и настройки сервера. Проверка показывает конкретную причину сбоя.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        PanelCard(
            title = "Проверка модулей",
            subtitle = if (integrations.isEmpty()) "Нет данных"
            else "${integrations.size} ${AppLanguage.t("модулей", "modules")}",
        ) {
            if (integrations.isEmpty()) {
                Text("Модули ещё не загрузились", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            integrations.forEach { module ->
                val result = health[module.id]
                val ok = result?.ok ?: (module.lastError.isNullOrBlank() && (!module.oauthSupported || module.authorized))
                val color = when {
                    !module.enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    result?.status == "error" || !module.lastError.isNullOrBlank() -> PanelError
                    module.oauthSupported && !module.authorized -> PanelWarn
                    else -> if (ok) panelOkColor() else PanelWarn
                }
                Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        HealthDot(color, 8)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(module.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                when {
                                    !module.enabled -> "Отключён"
                                    module.oauthSupported && !module.authorized -> "Требуется вход"
                                    result != null -> if (result.ok) "Готов" else "Ошибка"
                                    !module.lastError.isNullOrBlank() -> "Ошибка"
                                    else -> moduleStatusLabel(module.status)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = color,
                            )
                        }
                        Switch(
                            checked = module.enabled,
                            onCheckedChange = { value ->
                                scope.launch {
                                    try {
                                        api.setIntegrationEnabled(module.id, value)
                                        reload()
                                    } catch (e: Throwable) {
                                        message(friendlyError(e))
                                    }
                                }
                            },
                        )
                        TextButton(onClick = {
                            scope.launch {
                                try {
                                    val r = api.integrationHealth(module.id)
                                    health = health + (module.id to r)
                                    message(if (r.ok) "«${module.name}»: подключение в порядке" else "«${module.name}»: ${r.detail}")
                                    reload()
                                } catch (e: Throwable) {
                                    message(friendlyError(e))
                                }
                            }
                        }) { Text("Проверить") }
                    }
                    val detail = when {
                        module.oauthSupported && !module.authorized ->
                            "Нажмите «Подключить аккаунт», чтобы разрешить доступ"
                        result != null ->
                            if (result.detail.isBlank() || result.detail == "ok") "Проверка пройдена" else result.detail
                        !module.lastError.isNullOrBlank() -> module.lastError.orEmpty()
                        else -> ""
                    }
                    if (detail.isNotBlank()) {
                        Text(detail, Modifier.padding(start = 17.dp),
                            style = MaterialTheme.typography.bodySmall, color = color)
                    }
                    if (module.oauthSupported && !module.authorized) {
                        TextButton(onClick = {
                            scope.launch {
                                try {
                                    val oauthResult = api.integrationOAuthStart(module.id)
                                    val url = oauthResult["url"]?.jsonPrimitive?.contentOrNull
                                    if (url.isNullOrBlank()) {
                                        message(oauthResult["message"]?.jsonPrimitive?.contentOrNull ?: "OAuth не настроен")
                                    } else {
                                        message("Продолжите вход в браузере")
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                    }
                                } catch (e: Throwable) {
                                    message(friendlyError(e))
                                }
                            }
                        }) { Text("Подключить аккаунт") }
                    }
                }
                HorizontalDivider()
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !checking,
                    onClick = {
                        scope.launch {
                            checking = true
                            try {
                                val results = mutableMapOf<String, IntegrationHealthDto>()
                                integrations.forEach { module ->
                                    runCatching { api.integrationHealth(module.id) }
                                        .onSuccess { results[module.id] = it }
                                }
                                health = health + results
                                reload()
                            } catch (e: Throwable) {
                                message(friendlyError(e))
                            } finally {
                                checking = false
                            }
                        }
                    },
                ) { Text(if (checking) "Проверяю…" else "Проверить все") }
                OutlinedButton(onClick = { refresh++ }) { Text("Обновить") }
            }
        }

        Text("Афина", style = MaterialTheme.typography.titleMedium)
        PanelLink("Голосовая активация", "Имя, сигнал, строгая проверка, микрофон") { onOpenPage("wake") }
        PanelLink("Речь и голос", "TTS-движок, голос, скорость") { onOpenPage("speech") }
        PanelLink("Голосовые образцы", "Регистрация голоса владельца и членов семьи") { onOpenPage("voice") }
        PanelLink("Язык интерфейса", "Русский или English") { onOpenPage("language") }

        Text("Модели и данные", style = MaterialTheme.typography.titleMedium)
        PanelLink("Языковые модели", "Провайдер, модель, лимиты и расход") { onOpenPage("llm") }
        PanelLink("Каталог модулей", "Скачать дополнительные расширения") { onOpenPage("catalog") }
        PanelLink("Интеграции", "Настройки и удаление установленных расширений") { onOpenPage("integrations") }
        PanelLink("Функции телефона", "Будильники, таймеры, календарь, контакты и разрешения Android") {
            onOpenPage("phone_permissions")
        }

        Text("Доступ и сервер", style = MaterialTheme.typography.titleMedium)
        PanelLink("Профиль", "Пользователь, пароль, выход") { onOpenPage("profile") }
        PanelLink("Пользователи", "Создание и роли членов семьи") { onOpenPage("users") }
        PanelLink("Безопасность", "Память, подтверждения, доступ") { onOpenPage("security") }
        PanelLink("Сервер", "Адрес, сопряжение, запуск") { onOpenPage("server") }
        PanelLink("Экран и дашборд", "Постоянный экран и панель на столе") { onOpenPage("display") }

        Text("Диагностика", style = MaterialTheme.typography.titleMedium)
        PanelLink("Диагностика", "Технические подробности") { onOpenPage("diagnostics") }
        PanelLink("Трассировки", "Маршрут, модель и инструменты") { onOpenPage("traces") }
        PanelLink("Проверка команды", "Чат и тест микрофона") { onOpenPage("chat") }
        Spacer(Modifier.height(8.dp))
    }
}

// -------------------------------------------------------------- integrations

@Composable
fun IntegrationsPanelScreen(
    api: LocalApi,
    message: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var modules by remember { mutableStateOf<List<IntegrationDto>>(emptyList()) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var removeTarget by remember { mutableStateOf<IntegrationDto?>(null) }

    LaunchedEffect(refresh) {
        loading = true
        error = null
        try { modules = api.integrations() } catch (e: Throwable) { error = friendlyError(e) } finally { loading = false }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Интеграции", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Модули, которые Афина может вызывать. Администратор сервера не видит чужие личные данные; настройки применяются к текущему владельцу.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (modules.isEmpty() && !loading) {
            Text("Модули не установлены", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        modules.forEach { module ->
            IntegrationCard(
                api = api,
                module = module,
                expanded = expanded == module.id,
                onToggleExpand = { expanded = if (expanded == module.id) null else module.id },
                onEnabled = { value ->
                    scope.launch {
                        try {
                            api.setIntegrationEnabled(module.id, value)
                            modules = api.integrations()
                        } catch (e: Throwable) {
                            message(friendlyError(e))
                        }
                    }
                },
                onHealth = {
                    scope.launch {
                        try {
                            val r = api.integrationHealth(module.id)
                            message(if (r.ok) "«${module.name}»: ${r.detail}" else "«${module.name}»: ${r.detail}")
                            modules = api.integrations()
                        } catch (e: Throwable) {
                            message(friendlyError(e))
                        }
                    }
                },
                onOAuth = {
                    scope.launch {
                        try {
                            val result = api.integrationOAuthStart(module.id)
                            val url = result["url"]?.jsonPrimitive?.contentOrNull
                            if (url.isNullOrBlank()) {
                                message(result["message"]?.jsonPrimitive?.contentOrNull ?: "OAuth не настроен")
                            } else {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                message("Продолжите вход в браузере")
                            }
                        } catch (e: Throwable) {
                            message(friendlyError(e))
                        }
                    }
                },
                onRemove = { removeTarget = module },
                onSaved = { refresh++ },
                message = message,
            )
        }
        Spacer(Modifier.height(8.dp))
    }

    removeTarget?.let { module ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text("Удалить «${module.name}»?") },
            text = { Text("Модуль и его настройки будут удалены для вашей учётной записи. Встроенные модули удалить нельзя.") },
            confirmButton = {
                TextButton(onClick = {
                    removeTarget = null
                    scope.launch {
                        try {
                            api.deleteIntegration(module.id)
                            message("«${module.name}» удалён")
                            refresh++
                        } catch (e: Throwable) {
                            message(friendlyError(e))
                        }
                    }
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun IntegrationCard(
    api: LocalApi,
    module: IntegrationDto,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onEnabled: (Boolean) -> Unit,
    onHealth: () -> Unit,
    onOAuth: () -> Unit,
    onRemove: () -> Unit,
    onSaved: () -> Unit,
    message: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onToggleExpand)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HealthDot(
                    when {
                        !module.enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                        !module.lastError.isNullOrBlank() -> PanelError
                        module.oauthSupported && !module.authorized -> PanelWarn
                        else -> PanelOk
                    },
                    8,
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(module.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${module.type} · ${module.version} · ${module.author.ifBlank { "Афина" }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = module.enabled, onCheckedChange = onEnabled)
            }
            Text(module.description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (module.permissions.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    module.permissions.take(5).forEach { PanelPill(it, MaterialTheme.colorScheme.primary) }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        !module.enabled -> "Отключён"
                        !module.lastError.isNullOrBlank() -> module.lastError.orEmpty()
                        module.oauthSupported && !module.authorized -> "Требуется вход в аккаунт"
                        else -> "Готов"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        !module.lastError.isNullOrBlank() -> MaterialTheme.colorScheme.error
                        module.oauthSupported && !module.authorized -> PanelWarn
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = onHealth) { Text("Проверить") }
                if (module.canRemove) {
                    TextButton(onClick = onRemove) { Text("Удалить") }
                }
            }
            if (expanded) {
                HorizontalDivider()
                if (module.oauthSupported) {
                    Button(onClick = onOAuth, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (module.authorized) "Переподключить аккаунт" else "Подключить аккаунт")
                    }
                }
                IntegrationSettingsForm(api, module, onSaved, message)
            }
        }
    }
}

@Composable
private fun IntegrationSettingsForm(
    api: LocalApi,
    module: IntegrationDto,
    onSaved: () -> Unit,
    message: (String) -> Unit,
) {
    val props = (module.settingsSchema as? JsonObject)?.get("properties") as? JsonObject
    if (props == null || props.isEmpty()) {
        Text("У модуля нет пользовательских настроек",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val scope = rememberCoroutineScope()
    val values = remember(module.id) { mutableStateMapOf<String, String>() }
    val bools = remember(module.id) { mutableStateMapOf<String, Boolean>() }
    val secrets = remember(module.id) { mutableStateMapOf<String, String>() }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(module.id) {
        props.forEach { (name, element) ->
            val spec = element as? JsonObject ?: return@forEach
            val format = spec.panelString("format")
            val type = spec.panelString("type")
            if (format == "password") return@forEach
            if (type == "boolean") {
                bools[name] = (module.settings as? JsonObject)?.get(name)?.jsonPrimitive?.booleanOrNull ?: false
            } else {
                values[name] = (module.settings as? JsonObject)?.get(name)?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Настройки", style = MaterialTheme.typography.titleSmall)
        props.forEach { (name, element) ->
            val spec = element as? JsonObject ?: return@forEach
            val title = spec.panelString("title").ifBlank { name }
            val format = spec.panelString("format")
            val type = spec.panelString("type")
            val enumValues = (spec["enum"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            when {
                format == "password" -> {
                    OutlinedTextField(
                        value = secrets[name].orEmpty(),
                        onValueChange = { secrets[name] = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(title) },
                        placeholder = {
                            Text(if (name in module.secretFields) "сохранён — введите новый, чтобы заменить" else "не задан")
                        },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
                type == "boolean" -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = bools[name] ?: false,
                            onCheckedChange = { bools[name] = it },
                        )
                    }
                }
                enumValues.isNotEmpty() -> {
                    Text(title, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        enumValues.forEach { option ->
                            FilterChip(
                                selected = values[name] == option,
                                onClick = { values[name] = option },
                                label = { Text(option) },
                            )
                        }
                    }
                }
                else -> {
                    OutlinedTextField(
                        value = values[name].orEmpty(),
                        onValueChange = { values[name] = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(title) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = when (type) {
                                "integer", "number" -> KeyboardType.Number
                                else -> KeyboardType.Text
                            },
                        ),
                    )
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !saving,
            onClick = {
                scope.launch {
                    saving = true
                    error = null
                    try {
                        val payload = buildJsonObject {
                            props.forEach { (name, element) ->
                                val spec = element as? JsonObject ?: return@forEach
                                val format = spec.panelString("format")
                                val type = spec.panelString("type")
                                if (format == "password") {
                                    val value = secrets[name]
                                    if (!value.isNullOrBlank()) put(name, value)
                                } else if (type == "boolean") {
                                    put(name, bools[name] ?: false)
                                } else {
                                    val raw = values[name].orEmpty().trim()
                                    if (raw.isNotEmpty()) {
                                        when (type) {
                                            "integer" -> raw.toLongOrNull()?.let { put(name, it) }
                                            "number" -> raw.toDoubleOrNull()?.let { put(name, it) }
                                            else -> put(name, raw)
                                        }
                                    }
                                }
                            }
                        }
                        api.updateIntegrationSettings(module.id, payload)
                        secrets.clear()
                        message("Настройки «${module.name}» сохранены")
                        onSaved()
                    } catch (e: Throwable) {
                        error = friendlyError(e)
                    } finally {
                        saving = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (saving) "Сохраняю…" else "Сохранить настройки") }
    }
}
