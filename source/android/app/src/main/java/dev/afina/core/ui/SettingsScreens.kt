@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.afina.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.app.TimePickerDialog
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Intent
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.AssistantService
import dev.afina.core.app.LocalApi
import dev.afina.core.i18n.AppLanguage
import dev.afina.core.i18n.LocalUiLanguage
import dev.afina.core.i18n.UiLanguage
import dev.afina.core.llm.LlmProviderConfig
import dev.afina.core.model.Role
import dev.afina.core.model.UserAccount
import dev.afina.core.security.PairingCode
import dev.afina.core.storage.SettingDef
import dev.afina.core.storage.SettingGroup
import dev.afina.core.storage.SettingType
import dev.afina.core.storage.SettingsRegistry
import dev.afina.core.tts.TtsConfig
import dev.afina.core.wake.WakeMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

private fun JsonObject.s(key: String): String? =
    get(key)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }

private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
private fun JsonObject.arr(key: String): JsonArray? = get(key) as? JsonArray

@Composable
fun SettingsScreen(runtime: AssistantRuntime, api: LocalApi, onPage: (String) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Настройки", style = MaterialTheme.typography.headlineMedium)
        Text("Всё важное — в одном месте.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        SettingCard("Профиль", "Пользователь, пароль, выход") { onPage("profile") }
        SettingCard("Язык интерфейса", "Русский или English") { onPage("language") }
        SettingCard(
            AppLanguage.t("Характер Афины", "Afina's character"),
            AppLanguage.t("Тон, обращение, возражения, юмор и инициатива", "Tone, address, disagreement, humor and initiative"),
        ) { onPage("personality") }
        SettingCard("Пользователи", "Создание и роли членов семьи") { onPage("users") }
        SettingCard("Голос", "Регистрация голосовых образцов") { onPage("voice") }
        SettingCard("Голосовая активация", "Афина, сигнал, строгая проверка голоса") { onPage("wake") }
        SettingCard("Речь и голос", "TTS-движок, голос, произношение") { onPage("speech") }
        SettingCard("Языковые модели", "Kilo Auto Free и свои провайдеры") { onPage("llm") }
        SettingCard("Обновления", "Версия приложения и выпуск на GitHub") { onPage("updates") }
        SettingCard("Веб-поиск", "Локальный SearXNG и другие провайдеры") { onPage("web") }
        SettingCard("Устройства", "Телефоны и компьютеры") { onPage("devices") }
        SettingCard("Окружение и автоматизация", "Источники, правила, опыты и журнал модулей") { onPage("panels") }
        SettingCard("Безопасность", "Память, подтверждения, доступ") { onPage("security") }
        SettingCard("Сервер", "Адрес, сопряжение, запуск") { onPage("server") }
        SettingCard("Экран и дашборд", "Постоянный экран и панель на столе") { onPage("display") }
        SettingCard("Диагностика", "Только технические подробности") { onPage("diagnostics") }
        SettingCard("Трассировки", "Маршрут, модель, инструменты и стадии") { onPage("traces") }
    }
}

@Composable
private fun SettingCard(title: String, subtitle: String, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SettingsDetailScreen(
    page: String,
    runtime: AssistantRuntime,
    api: LocalApi,
    onBack: () -> Unit,
    onLogout: () -> Unit,
    onRequestMic: () -> Unit,
    message: (String) -> Unit,
    onNavigate: (String) -> Unit = {},
    chatDraft: String? = null,
) {
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(pageTitle(page)) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Назад") } },
        )
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (page) {
                "profile" -> ProfileScreen(runtime, api, onLogout, message)
                "language" -> LanguageScreen(runtime)
                "personality" -> PersonalityScreen(runtime, message)
                "users" -> UsersScreen(api, message)
                "voice" -> VoiceEnrollmentScreen(runtime, api, message)
                "wake" -> WakeSettingsScreen(runtime, message)
                "speech" -> SpeechSettingsScreen(runtime, message)
                "llm" -> LlmScreen(api, message)
                "updates" -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    CoreUpdateCard(runtime, message)
                }
                "web" -> WebScreen(api, message)
                "devices" -> DevicesScreen(runtime, api, message)
                "security" -> SecurityScreen()
                "server" -> ServerScreen(runtime, message)
                "display" -> DisplaySettingsScreen(runtime)
                "diagnostics" -> DiagnosticsScreen(api)
                "traces" -> TracesScreen(api)
                "integrations" -> IntegrationsPanelScreen(api, message)
                "panels" -> ModulePanelsScreen(runtime)
                "catalog" -> ModuleCatalogScreen(api) { onNavigate("integrations") }
                "phone_permissions" -> PhonePermissionsScreen()
                "chat" -> ChatScreen(runtime, api, onRequestMic, message, initialDraft = chatDraft)
                else -> Text("Раздел не найден")
            }
        }
    }
}

private fun pageTitle(page: String) = when (page) {
    "profile" -> "Профиль"
    "language" -> "Язык интерфейса"
    "personality" -> AppLanguage.t("Характер Афины", "Afina's character")
    "users" -> "Пользователи"
    "voice" -> "Голос"
    "wake" -> "Голосовая активация"
    "speech" -> "Речь и голос"
    "llm" -> "Языковые модели"
    "updates" -> "Обновления"
    "web" -> "Веб-поиск"
    "devices" -> "Устройства"
    "security" -> "Безопасность"
    "server" -> "Сервер"
    "display" -> "Экран и дашборд"
    "diagnostics" -> "Диагностика"
    "traces" -> "Трассировки"
    "integrations" -> "Интеграции"
    "panels" -> "Окружение и автоматизация"
    "catalog" -> "Каталог модулей"
    "phone_permissions" -> "Функции телефона"
    "memory" -> "Память"
    "chat" -> "Чат"
    else -> "Настройки"
}

@Composable
private fun SpeechSettingsScreen(runtime: AssistantRuntime, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val gateway = runtime.speech.ttsGateway
    var config by remember { mutableStateOf(gateway.currentConfig()) }
    var status by remember { mutableStateOf<JsonObject?>(gateway.statusJson()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testText by remember {
        mutableStateOf(
            AppLanguage.t(
                "Привет! Это проверка голоса Компаньона.",
                "Hello! This is a voice test.",
            ),
        )
    }
    var dictFrom by remember { mutableStateOf("") }
    var dictTo by remember { mutableStateOf("") }

    fun refresh() {
        status = gateway.statusJson()
        config = gateway.currentConfig()
    }

    fun apply(next: TtsConfig, note: String) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { gateway.updateConfig(next) }
                refresh()
                message(note)
            } catch (e: Throwable) {
                error = friendlyError(e)
            } finally {
                busy = false
            }
        }
    }

    fun speak(text: String, voice: String, engine: String = "silero") {
        if (busy || text.isBlank()) return
        busy = true
        error = null
        scope.launch {
            try {
                val chunk = withContext(Dispatchers.IO) {
                    gateway.sample(text, engine, voice, config.speed, config.sampleRate)
                }
                withContext(Dispatchers.IO) { playWavBlocking(chunk.wav) }
                refresh()
                message("Синтез: ${"%.0f".format(chunk.totalMs)} мс, RTF ${"%.2f".format(
                    if (chunk.audioMs > 0) chunk.totalMs / chunk.audioMs else 0.0)}")
            } catch (e: Throwable) {
                error = friendlyError(e)
            } finally {
                busy = false
            }
        }
    }

    val caps = status?.obj("capabilities")
    val voices = status?.arr("voices")?.map { it.jsonObject } ?: emptyList()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Речь и голос", style = MaterialTheme.typography.headlineMedium)
        val engine = status?.s("engine") ?: "—"
        val model = status?.s("model") ?: "—"
        Text("${AppLanguage.t("Движок", "Engine")}: $engine", style = MaterialTheme.typography.titleMedium)
        Text(model, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(if (status?.s("loaded") == "true") "Модель загружена" else "Модель не загружена",
            color = if (status?.s("loaded") == "true") MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.error)
        val fallback = status?.s("fallbackReason").orEmpty()
        if (fallback.isNotBlank()) Text("${AppLanguage.t("Резерв", "Fallback")}: $fallback", color = MaterialTheme.colorScheme.error)
        val engineError = status?.s("error").orEmpty()
        if (engineError.isNotBlank() && engineError != fallback) {
            Text("${AppLanguage.t("Ошибка", "Error")}: $engineError", color = MaterialTheme.colorScheme.error)
        }
        Text("${AppLanguage.t("Голос", "Voice")}: ${status?.s("voice") ?: "—"}", style = MaterialTheme.typography.bodyMedium)
        Text("${AppLanguage.t("Выход", "Output")}: ${status?.s("outputSampleRate") ?: "—"} " +
            AppLanguage.t("Гц", "Hz") + " • " +
            "${AppLanguage.t("движок", "engine")}: ${caps?.s("sampleRate") ?: "—"} " +
            AppLanguage.t("Гц", "Hz") + " • " +
            "${AppLanguage.t("ударения", "stress")}: ${AppLanguage.translate(yesNo(caps?.s("stress")))} • " +
            "ё: ${AppLanguage.translate(yesNo(caps?.s("yo")))} • " +
            "${AppLanguage.t("паузы", "pauses")}: ${AppLanguage.translate(yesNo(caps?.s("pauses")))} • " +
            "SSML: ${AppLanguage.translate(yesNo(caps?.s("ssml")))}",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        Text("Движок", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    apply(
                        config.copy(engine = "silero-local", voice = "kseniya-local"),
                        "Движок: Silero Local (в процессе)",
                    )
                },
                enabled = !busy,
            ) { Text(if (config.engine == "silero-local") "✓ Локальный" else "Локальный") }
            OutlinedButton(
                onClick = {
                    apply(
                        config.copy(engine = "silero", voice = "kseniya-ru"),
                        "Движок: Silero RuVoice (фон)",
                    )
                },
                enabled = !busy,
            ) { Text(if (config.engine == "silero") "✓ RuVoice" else "RuVoice (фон)") }
        }
        Text(
            AppLanguage.t(
                "Локальный синтез идёт в процессе приложения и получает все ядра дашборда. " +
                    "Модель лежит в files/models/tts/silero-local. RuVoice остаётся запасным вариантом.",
                "Local synthesis runs inside the app and uses all dashboard cores. " +
                    "The model lives in files/models/tts/silero-local. RuVoice remains the fallback.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("Голос", style = MaterialTheme.typography.titleMedium)
        voices.forEach { v ->
            val id = v.s("id") ?: return@forEach
            val label = v.s("label") ?: id
            val shownLabel = AppLanguage.translate(label)
            val selected = config.voice == id || (config.voice.isBlank() && status?.s("voice") == id)
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                OutlinedButton(
                    modifier = Modifier.weight(1f).padding(vertical = 2.dp),
                    enabled = !busy,
                    onClick = { apply(config.copy(voice = id), "Голос: $label") },
                ) { Text(if (selected) "✓ $shownLabel" else shownLabel) }
                TextButton(enabled = !busy, onClick = {
                    speak("Привет! Это голос $label. Как тебе моё звучание?", id, config.engine)
                }) { Text("Сэмпл") }
            }
        }
        Text("Частота дискретизации", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { apply(config.copy(sampleRate = 24_000), "Частота: 24 кГц") },
                enabled = !busy) { Text(if (config.sampleRate == 24_000) "✓ 24 кГц" else "24 кГц") }
            OutlinedButton(onClick = { apply(config.copy(sampleRate = 48_000), "Частота: 48 кГц") },
                enabled = !busy) { Text(if (config.sampleRate == 48_000) "✓ 48 кГц" else "48 кГц") }
        }
        Text("${AppLanguage.t("Темп", "Speed")}: ${String.format(AppLanguage.locale(), "%.2f", config.speed)}×", style = MaterialTheme.typography.titleMedium)
        Slider(
            value = config.speed,
            onValueChange = { config = config.copy(speed = it) },
            onValueChangeFinished = { apply(config, "${AppLanguage.t("Темп", "Speed")}: ${String.format(AppLanguage.locale(), "%.2f", config.speed)}×") },
            valueRange = 0.5f..2.0f,
            enabled = !busy,
        )
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(config.autoStress, { apply(config.copy(autoStress = it), "Ударения: ${yesNo(it.toString())}") },
                enabled = !busy)
            Text("Автоматические ударения")
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(config.restoreYo, { apply(config.copy(restoreYo = it), "Буква ё: ${yesNo(it.toString())}") },
                enabled = !busy)
            Text("Восстанавливать ё")
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(config.expressive, { apply(config.copy(expressive = it), "Интонации: ${yesNo(it.toString())}") },
                enabled = !busy)
            Text("Выразительные интонации")
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(config.pauses, { apply(config.copy(pauses = it), "Паузы: ${yesNo(it.toString())}") },
                enabled = !busy)
            Text("Паузы между абзацами")
        }

        Text("Проверка синтеза", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(testText, { testText = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text("Текст для прослушивания") }, minLines = 2)
        Button(
            enabled = !busy && testText.isNotBlank(),
            onClick = {
                val voice = config.voice.ifBlank { status?.s("voice").orEmpty() }
                speak(testText, voice, config.engine)
            },
        ) { Text(if (busy) "Синтезирую…" else "Прослушать") }
        val last = status?.obj("lastSynthesis")
        if (last != null) {
            val total = last.s("totalMs")?.toDoubleOrNull() ?: 0.0
            val rtf = last.s("rtf")?.toDoubleOrNull() ?: 0.0
            Text("Последний синтез: ${"%.0f".format(total)} мс • RTF ${"%.2f".format(rtf)} • " +
                "${last.s("sampleRate")} Гц", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("RAM: ${status?.s("ramMb") ?: "—"} МБ", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text("Словарь произношения", style = MaterialTheme.typography.titleMedium)
        Text("Слева — как в тексте, справа — как произносить. Для ударения используйте формат движка.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(dictFrom, { dictFrom = it }, label = { Text("Слово") },
                modifier = Modifier.weight(1f), singleLine = true)
            OutlinedTextField(dictTo, { dictTo = it }, label = { Text("Произношение") },
                modifier = Modifier.weight(1f), singleLine = true)
        }
        Button(enabled = !busy && dictFrom.isNotBlank() && dictTo.isNotBlank(), onClick = {
            val next = config.copy(dictionary = config.dictionary + (dictFrom to dictTo))
            dictFrom = ""; dictTo = ""
            apply(next, "Словарь обновлён")
        }) { Text("Добавить") }
        config.dictionary.forEach { (from, to) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("$from → $to", modifier = Modifier.weight(1f))
                TextButton(enabled = !busy, onClick = {
                    apply(config.copy(dictionary = config.dictionary - from), "Запись удалена")
                }) { Text("Удалить") }
            }
        }
    }
}

private fun yesNo(value: String?): String = when (value) {
    null, "", "false" -> "нет"
    else -> "да"
}

@Composable
private fun LanguageScreen(runtime: AssistantRuntime) {
    val current = LocalUiLanguage.current
    fun choose(language: UiLanguage) {
        runtime.store.setSetting("ui_language", language.code)
        AppLanguage.set(language)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Язык интерфейса", style = MaterialTheme.typography.headlineMedium)
        Text(
            AppLanguage.t(
                "Подписи, подсказки и настройки. Перезапускать приложение не нужно.",
                "Labels, hints and settings. The app does not need a restart.",
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        LanguageChoice(
            title = "Русский",
            subtitle = AppLanguage.t("Русский интерфейс", "Russian interface"),
            selected = current == UiLanguage.RU,
        ) { choose(UiLanguage.RU) }
        LanguageChoice(
            title = "English",
            subtitle = "English interface",
            selected = current == UiLanguage.EN,
        ) { choose(UiLanguage.EN) }
        Spacer(Modifier.height(16.dp))
        Text(
            AppLanguage.t(
                "Голосовые модели пока русские. Английский меняет интерфейс, команды и ответы " +
                    "языковой модели остаются на языке запроса.",
                "Voice models are still Russian. English changes the interface; commands and " +
                    "language-model answers stay in the language of the request.",
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun LanguageChoice(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(onClick = onClick),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            RadioButton(selected = selected, onClick = onClick)
        }
    }
}

@Composable
private fun ProfileScreen(runtime: AssistantRuntime, api: LocalApi, onLogout: () -> Unit, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var me by remember { mutableStateOf<dev.afina.core.model.StatusResponse?>(null) }
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { me = runCatching { api.me() }.getOrNull() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text(me?.userId ?: "Пользователь", style = MaterialTheme.typography.titleLarge)
        Text("${me?.role ?: ""} • ${me?.authLevel ?: ""}", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        Text("Смена пароля", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(current, { current = it }, label = { Text("Текущий пароль") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(next, { next = it }, label = { Text("Новый пароль") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(confirm, { confirm = it }, label = { Text("Повторите новый пароль") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        Button(
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            onClick = {
                error = null
                if (next != confirm) { error = "Пароли не совпадают."; return@Button }
                busy = true
                scope.launch {
                    try {
                        runtime.changePassword(current, next)
                        message("Пароль изменён.")
                        current = ""; next = ""; confirm = ""
                    } catch (e: Throwable) { error = friendlyError(e) }
                    finally { busy = false }
                }
            },
        ) { Text(if (busy) "Сохраняю…" else "Изменить пароль") }
        HorizontalDivider(Modifier.padding(vertical = 20.dp))
        OutlinedButton(onClick = {
            runtime.clearUserToken()
            runtime.tokens.remove("strong_token")
            onLogout()
        }, modifier = Modifier.fillMaxWidth()) { Text("Выйти из аккаунта") }
    }
}

@Composable
private fun UsersScreen(api: LocalApi, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var users by remember { mutableStateOf<List<UserAccount>>(emptyList()) }
    var userId by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var adminPassword by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(Role.USER) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    suspend fun load() {
        try { users = api.users() } catch (e: Throwable) { error = e.message }
    }
    LaunchedEffect(Unit) { load() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Пользователи", style = MaterialTheme.typography.headlineMedium)
        Text("Создание доступно администратору после подтверждения пароля.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        users.forEach { u ->
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text(u.displayName, style = MaterialTheme.typography.titleMedium)
                    Text("${u.userId} • ${u.role}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Text("Новый пользователь", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(userId, { userId = it }, label = { Text("Имя для входа") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(name, { name = it }, label = { Text("Отображаемое имя") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Пароль (8+ символов)") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(adminPassword, { adminPassword = it }, label = { Text("Пароль администратора для подтверждения") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            FilterChip(selected = role == Role.USER, onClick = { role = Role.USER }, label = { Text("Пользователь") })
            FilterChip(selected = role == Role.ADMIN, onClick = { role = Role.ADMIN }, label = { Text("Администратор") })
            FilterChip(selected = role == Role.GUEST, onClick = { role = Role.GUEST }, label = { Text("Гость") })
        }
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Button(
            enabled = !busy && userId.isNotBlank() && password.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                error = null; busy = true
                scope.launch {
                    try {
                        if (runtimeStrongMissing(api)) {
                            val step = api.stepUp(adminPassword)
                            api.storeStrongToken(step.token)
                        }
                        api.createUser(userId.trim(), name.trim().ifBlank { userId.trim() }, role, password)
                        message("Пользователь ${userId.trim()} успешно создан.")
                        userId = ""; name = ""; password = ""; adminPassword = ""
                        load()
                    } catch (e: Throwable) {
                        error = friendlyError(e)
                    } finally { busy = false }
                }
            },
        ) { Text(if (busy) "Создаю…" else "Создать пользователя") }
        TextButton(onClick = { scope.launch { load() } }) { Text("Обновить список") }
    }
}

// Small helpers keep the Compose screen readable without exposing service IDs.
private fun runtimeStrongMissing(api: LocalApi): Boolean = api.strongToken().isNullOrBlank()

@Composable
private fun LlmScreen(api: LocalApi, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf<JsonObject?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var modelsFor by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    var adminPassword by remember { mutableStateOf("") }
    var strongReady by remember { mutableStateOf(!api.strongToken().isNullOrBlank()) }
    var status by remember { mutableStateOf<JsonObject?>(null) }
    var checking by remember { mutableStateOf(false) }
    var showProviderPicker by remember { mutableStateOf(false) }
    var templates by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var selectedTemplate by remember { mutableStateOf<JsonObject?>(null) }
    var providerKey by remember { mutableStateOf("") }
    var savingProvider by remember { mutableStateOf(false) }
    var keyFor by remember { mutableStateOf<String?>(null) }
    var newProviderKey by remember { mutableStateOf("") }
    var savingKey by remember { mutableStateOf(false) }
    suspend fun load() {
        try {
            config = api.llmConfig()
        } catch (e: Throwable) {
            var recovered = false
            if (e.message?.contains("invalid or revoked token") == true) {
                api.clearStrongToken()
                strongReady = false
                config = runCatching { api.llmConfig() }.getOrNull()
                recovered = config != null
            }
            if (!recovered) error = friendlyError(e)
        }
        status = runCatching { api.llmStatus() }.getOrNull()
    }
    LaunchedEffect(Unit) { load() }
    val cfg = config
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Языковые модели", style = MaterialTheme.typography.headlineMedium)
        Text(llmSummary(status), style = MaterialTheme.typography.titleMedium)
        Text(llmCheckedAt(status), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "При сбое Афина автоматически пробует Groq, OpenRouter Free, Kilo и Pollinations. " +
                "Порядок учитывает ошибки, скорость первого текста и качество профиля.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(enabled = !checking, onClick = {
            checking = true
            scope.launch {
                try {
                    val r = api.checkLlm()
                    val ok = r.s("ok") == "true"
                    message(if (ok) "Модель ответила." else (r.s("error") ?: "Модель недоступна."))
                    load()
                } catch (e: Throwable) {
                    error = friendlyError(e)
                } finally {
                    checking = false
                }
            }
        }) { Text(if (checking) "Проверяю…" else "Проверить подключение") }
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        if (!strongReady) {
            Text("Для переключения профиля подтвердите пароль администратора.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(adminPassword, { adminPassword = it }, label = { Text("Пароль администратора") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = {
                scope.launch {
                    try {
                        val r = api.stepUp(adminPassword)
                        api.storeStrongToken(r.token)
                        strongReady = true
                        adminPassword = ""
                        message("Подтверждение получено на 5 минут.")
                    } catch (e: Throwable) { error = friendlyError(e) }
                }
            }) { Text("Подтвердить") }
        } else {
            Text("Изменения профиля разрешены на 5 минут.", color = MaterialTheme.colorScheme.primary)
        }
        val active = cfg?.s("defaultProviderId")
        val fallbackId = cfg?.s("fallbackProviderId")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Провайдеры", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(
                enabled = strongReady,
                onClick = {
                    scope.launch {
                        try {
                            templates = api.llmTemplates().map { it.jsonObject }
                            selectedTemplate = null
                            providerKey = ""
                            showProviderPicker = true
                        } catch (e: Throwable) { error = friendlyError(e) }
                    }
                },
            ) { Text("Добавить") }
        }
        if (!fallbackId.isNullOrBlank()) {
            Text("Резерв при сбое: $fallbackId", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        cfg?.arr("providers")?.forEach { el ->
            val p = el.jsonObject
            val id = p.s("id") ?: return@forEach
            val name = p.s("name") ?: id
            val model = p.s("model") ?: ""
            val key = p.s("apiKeyConfigured") == "true"
            val keyless = p.s("requiresApiKey") == "false"
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.padding(14.dp)) {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    Text("${p.s("vendor") ?: ""} • $model", style = MaterialTheme.typography.bodySmall)
                    if (id == active) Text("Активный профиль", color = MaterialTheme.colorScheme.primary)
                    if (id == fallbackId) Text("Резервный профиль", color = MaterialTheme.colorScheme.primary)
                    if (!key && !keyless) Text("Ключ не настроен", color = MaterialTheme.colorScheme.error)
                    if (keyless) Text("Без ключа: бесплатный маршрутизатор", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                    if (p.s("autoSelect") == "true") {
                        Text("Авто-резерв при сбое", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    val key2 = p.s("apiKey2Configured") == "true"
                    val keyCount = p.s("keyCount") ?: "1"
                    val activeKey = p.s("activeKeyIndex") ?: "1"
                    if (key2) {
                        Text("Второй ключ настроен • активный $activeKey/$keyCount",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    } else if (!keyless) {
                        Text("Второй ключ не настроен", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            busy = id
                            scope.launch {
                                try { api.selectLlmProfile(id); message("Активный профиль: $name"); load() }
                                catch (e: Throwable) { error = e.message }
                                finally { busy = null }
                            }
                        }, enabled = busy == null) { Text(if (busy == id) "…" else "Сделать активным") }
                        TextButton(
                            enabled = strongReady,
                            onClick = {
                                scope.launch {
                                    try {
                                        api.selectLlmFallback(id)
                                        message("Резервный профиль: $name")
                                        load()
                                    } catch (e: Throwable) { error = friendlyError(e) }
                                }
                            },
                        ) { Text(if (id == fallbackId) "Резервный ✓" else "Сделать резервным") }
                        TextButton(onClick = {
                            scope.launch {
                                try {
                                    val r = api.testLlmProfile(id)
                                    message(if (r.s("ok") == "true") "Подключение работает." else "Ошибка: ${r.s("error") ?: "проверка"}")
                                } catch (e: Throwable) { error = e.message }
                            }
                        }) { Text("Проверить") }
                        TextButton(onClick = {
                            scope.launch {
                                try {
                                    val u = api.llmUsage(id)
                                    val usage = u.obj("usage")
                                    val monthly = usage?.obj("monthly")?.s("percent")
                                    message("Месячный лимит: ${monthly ?: "—"}%")
                                } catch (e: Throwable) { error = e.message }
                            }
                        }) { Text("Лимиты") }
                        TextButton(onClick = {
                            modelsFor = id
                            scope.launch {
                                try { models = api.llmModels(id) } catch (e: Throwable) { error = e.message }
                            }
                        }) { Text("Модели") }
                        if (!keyless) {
                            TextButton(
                                enabled = strongReady,
                                onClick = {
                                    keyFor = id
                                    newProviderKey = ""
                                },
                            ) { Text("Ключ") }
                        }
                    }
                }
            }
        }
        Text("Служебные идентификаторы скрыты. Ключ API здесь не отображается.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text("Режим общения", style = MaterialTheme.typography.titleMedium)
        Text("Интеллектуальный — свободный диалог через LLM. Экономный — сначала локальные команды. Офлайн — только локальные команды.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val currentMode = cfg?.s("mode") ?: status?.s("mode") ?: "normal"
            listOf("normal" to "Интеллектуальный", "economy" to "Экономный", "offline" to "Офлайн").forEach { (m, label) ->
                val selected = currentMode == m
                OutlinedButton(onClick = {
                    scope.launch {
                        try {
                            api.setAssistantMode(m)
                            message("Режим: $label")
                            load()
                        } catch (e: Throwable) { error = friendlyError(e) }
                    }
                }) { Text(if (selected) "✓ $label" else label) }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text("Рассуждение модели", style = MaterialTheme.typography.titleMedium)
        Text(
            "Авто — короткие команды и действия без рассуждения, объяснения и поиск — с разумным бюджетом. " +
                "Выкл — максимально быстро, без рассуждения для моделей, где это поддерживается.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val currentReasoning = cfg?.s("reasoningMode") ?: "auto"
            listOf(
                "auto" to "Авто", "off" to "Выкл", "low" to "Низкий",
                "medium" to "Средний", "high" to "Высокий",
            ).forEach { (m, label) ->
                val selected = currentReasoning == m
                OutlinedButton(
                    enabled = strongReady,
                    onClick = {
                        scope.launch {
                            try {
                                api.setReasoningMode(m)
                                message("Рассуждение: $label")
                                load()
                            } catch (e: Throwable) { error = friendlyError(e) }
                        }
                    },
                ) { Text(if (selected) "✓ $label" else label) }
            }
        }
    }
    if (showProviderPicker) {
        val selected = selectedTemplate
        AlertDialog(
            onDismissRequest = { showProviderPicker = false },
            title = { Text(if (selected == null) "Добавить провайдера" else selected.s("name") ?: "Провайдер") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (selected == null) {
                        val existing = cfg?.arr("providers")
                            ?.mapNotNull { it.jsonObject.s("id") }
                            ?.toSet().orEmpty()
                        val available = templates.filter { it.s("id") !in existing }
                        Text(
                            "Шаблон только заполняет адрес и модель. Ключ хранится зашифрованным и не показывается.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (available.isEmpty()) {
                            Text("Все доступные шаблоны уже добавлены.", modifier = Modifier.padding(top = 10.dp))
                        }
                        available.forEach { template ->
                            Card(
                                Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable {
                                    selectedTemplate = template
                                    providerKey = ""
                                },
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(template.s("name") ?: template.s("id") ?: "", style = MaterialTheme.typography.titleSmall)
                                    Text(template.s("model") ?: "", style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        template.s("note") ?: "",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    } else {
                        Text(selected.s("baseUrl") ?: "", style = MaterialTheme.typography.bodySmall)
                        Text(selected.s("model") ?: "", style = MaterialTheme.typography.bodySmall)
                        Text(
                            selected.s("note") ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        if (selected.s("requiresApiKey") != "false") {
                            OutlinedTextField(
                                value = providerKey,
                                onValueChange = { providerKey = it },
                                label = { Text("API-ключ") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (selected == null) {
                    TextButton(onClick = { showProviderPicker = false }) { Text("Закрыть") }
                } else {
                    TextButton(
                        enabled = !savingProvider &&
                            (selected.s("requiresApiKey") == "false" || providerKey.isNotBlank()),
                        onClick = {
                            savingProvider = true
                            scope.launch {
                                try {
                                    val id = selected.s("id") ?: error("template id missing")
                                    val profile = LlmProviderConfig(
                                        id = id,
                                        name = selected.s("name") ?: id,
                                        type = "openai",
                                        vendor = selected.s("vendor") ?: "custom",
                                        baseUrl = selected.s("baseUrl") ?: "",
                                        model = selected.s("model") ?: "",
                                        apiKey = providerKey.trim(),
                                        requiresApiKey = selected.s("requiresApiKey") != "false",
                                        maxOutputTokens = selected.s("maxOutputTokens")?.toIntOrNull() ?: 1200,
                                        supportsTools = selected.s("supportsTools") != "false",
                                        supportsStreaming = selected.s("supportsStreaming") != "false",
                                        supportsStructuredOutput = selected.s("supportsStructuredOutput") == "true",
                                        usageUrl = selected.s("usageUrl") ?: "",
                                    )
                                    val exists = cfg?.arr("providers")
                                        ?.any { it.jsonObject.s("id") == id } == true
                                    if (exists) api.updateLlmProfile(id, profile)
                                    else api.createLlmProfile(profile)
                                    message("Провайдер добавлен: ${profile.name}")
                                    showProviderPicker = false
                                    selectedTemplate = null
                                    providerKey = ""
                                    load()
                                } catch (e: Throwable) {
                                    error = friendlyError(e)
                                } finally {
                                    savingProvider = false
                                }
                            }
                        },
                    ) { Text(if (savingProvider) "Сохраняю…" else "Сохранить") }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (selected != null) selectedTemplate = null else showProviderPicker = false
                }) { Text(if (selected != null) "Назад" else "Отмена") }
            },
        )
    }
    if (keyFor != null) {
        val id = keyFor
        val p = cfg?.arr("providers")
            ?.map { it.jsonObject }
            ?.firstOrNull { it.s("id") == id }
        if (id != null && p != null) {
            AlertDialog(
                onDismissRequest = { keyFor = null },
                title = { Text("Ключ ${p.s("name") ?: id}") },
                text = {
                    Column {
                        Text("Новый ключ хранится зашифрованным и не показывается.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(
                            value = newProviderKey,
                            onValueChange = { newProviderKey = it },
                            label = { Text("API-ключ") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = newProviderKey.isNotBlank() && !savingKey,
                        onClick = {
                            savingKey = true
                            scope.launch {
                                try {
                                    val profile = LlmProviderConfig(
                                        id = id,
                                        name = p.s("name") ?: id,
                                        type = p.s("type") ?: "openai",
                                        vendor = p.s("vendor") ?: "custom",
                                        baseUrl = p.s("baseUrl") ?: "",
                                        model = p.s("model") ?: "",
                                        apiKey = newProviderKey.trim(),
                                        requiresApiKey = p.s("requiresApiKey") != "false",
                                        maxContextTokens = p.s("maxContextTokens")?.toIntOrNull() ?: 32_000,
                                        maxOutputTokens = p.s("maxOutputTokens")?.toIntOrNull() ?: 800,
                                        temperature = p.s("temperature")?.toDoubleOrNull() ?: 0.4,
                                        reasoningEffort = p.s("reasoningEffort") ?: "",
                                        supportsStreaming = p.s("supportsStreaming") != "false",
                                        supportsTools = p.s("supportsTools") != "false",
                                        enabled = p.s("enabled") != "false",
                                    )
                                    api.updateLlmProfile(id, profile)
                                    message("Ключ обновлён: ${profile.name}")
                                    keyFor = null
                                    newProviderKey = ""
                                    load()
                                } catch (e: Throwable) {
                                    error = friendlyError(e)
                                } finally {
                                    savingKey = false
                                }
                            }
                        },
                    ) { Text(if (savingKey) "Сохраняю…" else "Сохранить") }
                },
                dismissButton = { TextButton(onClick = { keyFor = null }) { Text("Отмена") } },
            )
        }
    }
    if (modelsFor != null) {
        AlertDialog(
            onDismissRequest = { modelsFor = null },
            title = { Text("Модели профиля") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (models.isEmpty()) Text("Загрузка…")
                    models.forEach { m -> Text(m, Modifier.fillMaxWidth().clickable {
                        val pid = modelsFor
                        scope.launch {
                            try {
                                if (pid != null) {
                                    val p = cfg?.arr("providers")?.map { it.jsonObject }
                                        ?.firstOrNull { it.s("id") == pid }
                                    if (p != null) {
                                        val profile = LlmProviderConfig(
                                            id = pid,
                                            name = p.s("name") ?: pid,
                                            type = p.s("type") ?: "openai",
                                            vendor = p.s("vendor") ?: "custom",
                                            baseUrl = p.s("baseUrl") ?: "https://api.openai.com/v1",
                                            model = m,
                                            apiKey = "",
                                            requiresApiKey = p.s("requiresApiKey") != "false",
                                            maxContextTokens = p.s("maxContextTokens")?.toIntOrNull() ?: 32_000,
                                            maxOutputTokens = p.s("maxOutputTokens")?.toIntOrNull() ?: 800,
                                            temperature = p.s("temperature")?.toDoubleOrNull() ?: 0.4,
                                            reasoningEffort = p.s("reasoningEffort") ?: "",
                                            supportsStreaming = p.s("supportsStreaming") != "false",
                                            supportsTools = p.s("supportsTools") != "false",
                                            enabled = true,
                                        )
                                        api.updateLlmProfile(pid, profile)
                                        message("Модель выбрана: $m")
                                        load()
                                    }
                                }
                            } catch (e: Throwable) { error = e.message }
                            modelsFor = null
                        }
                    }.padding(8.dp)) }
                }
            },
            confirmButton = { TextButton(onClick = { modelsFor = null }) { Text("Закрыть") } },
        )
    }
}

@Composable
private fun WebScreen(api: LocalApi, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    suspend fun load() {
        try { config = api.webConfig() } catch (e: Throwable) { error = e.message }
    }
    LaunchedEffect(Unit) { load() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Веб-поиск", style = MaterialTheme.typography.headlineMedium)
        Text("Живой поиск зависит от доступности выбранного провайдера.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        val active = config?.s("defaultProviderId")
        config?.arr("profiles")?.forEach { el ->
            val p = el.jsonObject; val id = p.s("id") ?: return@forEach
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.padding(14.dp)) {
                    Text(p.s("name") ?: id, style = MaterialTheme.typography.titleMedium)
                    Text("${p.s("type")} • ${p.s("baseUrl")}", style = MaterialTheme.typography.bodySmall)
                    if (id == active) Text("Активный", color = MaterialTheme.colorScheme.primary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            scope.launch {
                                try { api.selectWebProfile(id); message("Поиск: ${p.s("name") ?: id}"); load() }
                                catch (e: Throwable) { error = e.message }
                            }
                        }) { Text("Сделать активным") }
                        TextButton(onClick = {
                            scope.launch {
                                try {
                                    val r = api.testWebProfile(id)
                                    message(if (r.s("ok") == "true") "Поиск работает." else "Ошибка: ${r.s("error")}")
                                } catch (e: Throwable) { error = e.message }
                            }
                        }) { Text("Проверить") }
                    }
                }
            }
        }
        Text("Ключи поисковых сервисов не возвращаются в интерфейс.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun DevicesScreen(runtime: AssistantRuntime, api: LocalApi, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var devices by remember { mutableStateOf<List<dev.afina.core.model.DeviceAccount>>(emptyList()) }
    var overview by remember { mutableStateOf<dev.afina.core.model.ServerOverviewResponse?>(null) }
    var pairing by remember { mutableStateOf<PairingCode?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var adminPassword by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        devices = api.devices()
        overview = runCatching { api.serverOverview() }.getOrNull()
    }
    LaunchedEffect(Unit) {
        try { reload() } catch (e: Throwable) { error = friendlyError(e) }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Устройства", style = MaterialTheme.typography.headlineMedium)
        Text("Телефоны и компьютеры, которым разрешён доступ. Новый клиент подключается по адресу и одноразовому коду.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Card(Modifier.fillMaxWidth().padding(top = 10.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Подключить клиент", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Сервер: ${runtime.boundAddress}:8443",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    "На Windows или Android выберите «Подключить по адресу» и введите этот адрес с кодом ниже.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { pairing = runtime.auth.newPairingCode() }) {
                    Text("Создать код сопряжения")
                }
                pairing?.let { p ->
                    val left = ((p.expiresAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                    Text(
                        p.code.chunked(3).joinToString(" "),
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        "Код одноразовый, действует ещё ${left / 60}:${(left % 60).toString().padStart(2, '0')}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (runtime.tlsFingerprint.isNotBlank()) {
                    Text(
                        "TLS-отпечаток установки",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer {
                        Text(
                            runtime.tlsFingerprint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(runtime.tlsFingerprint))
                        message("Отпечаток скопирован")
                    }) { Text("Скопировать отпечаток") }
                }
            }
        }

        Text("Сопряжённые устройства", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
        OutlinedTextField(adminPassword, { adminPassword = it },
            label = { Text("Пароль администратора для отзыва") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp))

        devices.forEach { d ->
            val local = d.deviceId == runtime.localDeviceId()
            val conn = overview?.connections?.firstOrNull { it.deviceId == d.deviceId }
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(
                                    when {
                                        local -> MaterialTheme.colorScheme.primary
                                        conn?.online == true -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    RoundedCornerShape(50),
                                ),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(d.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        if (local) Text("это сервер", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else if (conn?.online == true) Text("на связи", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        listOfNotNull(
                            d.role.name.lowercase(),
                            d.ownerUserId?.let { "владелец $it" },
                            conn?.appVersion?.let { "версия $it" },
                            conn?.lastSeen?.let { "был(а) ${formatPanelTime(it)}" },
                            conn?.tools?.takeIf { it > 0 }?.let { "$it инстр." },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!local) {
                        TextButton(
                            enabled = busy == null,
                            onClick = {
                                busy = d.deviceId
                                scope.launch {
                                    try {
                                        if (api.strongToken().isNullOrBlank()) {
                                            if (adminPassword.isBlank()) {
                                                error = "Введите пароль администратора."
                                                return@launch
                                            }
                                            api.storeStrongToken(api.stepUp(adminPassword).token)
                                        }
                                        api.revokeDevice(d.deviceId)
                                        reload()
                                        message("Устройство отозвано: ${d.name}")
                                    } catch (e: Throwable) {
                                        error = friendlyError(e)
                                    } finally {
                                        busy = null
                                    }
                                }
                            },
                        ) { Text(if (busy == d.deviceId) "Отзываю…" else "Отозвать доступ") }
                    }
                }
            }
        }
        if (devices.isEmpty()) {
            Text("Пока только это устройство. Создайте код и подключите первый клиент.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { scope.launch { try { reload() } catch (_: Throwable) {} } }) {
            Text("Обновить")
        }
    }
}

@Composable
private fun SecurityScreen() {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Безопасность", style = MaterialTheme.typography.headlineMedium)
        SecurityItem("Память", "Личные записи изолированы по пользователю и не отправляются в облако без разрешения.")
        SecurityItem("Подтверждения", "Чувствительные действия требуют подтверждения на авторизованном клиенте.")
        SecurityItem("Голос", "Голосовая идентификация не заменяет пароль для критических действий.")
        SecurityItem("Ключи", "API-ключи хранятся зашифрованными и не отображаются в интерфейсе.")
    }
}

@Composable
private fun SecurityItem(title: String, text: String) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DisplaySettingsScreen(runtime: AssistantRuntime) {
    val context = LocalContext.current
    val settings = runtime.settings
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var onStart by remember { mutableStateOf(runtime.store.getSetting("dashboard_on_start") == "1") }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(settings.exportJson().toByteArray(Charsets.UTF_8))
                        } ?: error("no stream")
                    }
                }.isSuccess
                message = if (ok) "Настройки сохранены" else "Не удалось сохранить файл"
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val count = runCatching {
                    withContext(Dispatchers.IO) {
                        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                            ?: error("no stream")
                        settings.importJson(text)
                    }
                }.getOrDefault(-1)
                message = if (count >= 0) "Импортировано ключей: $count" else "Не удалось прочитать файл"
                refresh++
            }
        }
    }

    fun changed() {
        refresh++
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Экран и дашборд", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Режим витрины для телефона на столе: истинно чёрный фон, минимальная подсветка, " +
                "ночной минимум и защита панели от выгорания.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        Card(Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Открывать дашборд при запуске", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "После открытия приложения и после перезагрузки, если система разрешит автозапуск.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = onStart,
                    onCheckedChange = {
                        onStart = it
                        runtime.store.setSetting("dashboard_on_start", if (it) "1" else "0")
                    },
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        Text("OLED и энергия", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))

        key(refresh) {
            val profile = settings.getEnum("oled_profile")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Профиль", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Профиль меняет только яркости и частоты опроса. Ручное изменение переводит его в custom.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (choice in listOf("economy", "balanced", "bright", "custom")) {
                            FilterChip(
                                selected = profile == choice,
                                onClick = { settings.setProfile(choice); changed() },
                                label = { Text(choice) },
                            )
                        }
                    }
                }
            }

            for (group in listOf(SettingGroup.BRIGHTNESS, SettingGroup.MODES, SettingGroup.NIGHT, SettingGroup.MOTION, SettingGroup.POWER)) {
                Spacer(Modifier.height(12.dp))
                Text(group.title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                for (def in settings.group(group)) {
                    SettingRow(def, settings, ::changed)
                    Spacer(Modifier.height(8.dp))
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { context.startActivity(Intent(context, ScreenTestActivity::class.java)) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Проверка экрана (серый 50 %)")
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { exportLauncher.launch("jarvis-settings-${System.currentTimeMillis()}.json") },
                modifier = Modifier.weight(1f),
            ) { Text("Экспорт") }
            OutlinedButton(
                onClick = { importLauncher.launch(arrayOf("application/json", "text/plain")) },
                modifier = Modifier.weight(1f),
            ) { Text("Импорт") }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = {
                settings.resetAll()
                onStart = runtime.store.getSetting("dashboard_on_start") == "1"
                message = "Сброшено к значениям по умолчанию"
                changed()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Сбросить к значениям по умолчанию")
        }
        message?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Яркость окна задаётся только дашбордом; системная яркость не меняется и WRITE_SETTINGS не нужен. " +
                "Полное гашение — опция, по умолчанию выключено.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingRow(def: SettingDef, settings: SettingsRegistry, onChanged: () -> Unit) {
    val ctx = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(def.title, style = MaterialTheme.typography.titleSmall)
                    if (def.hint.isNotBlank()) {
                        Text(
                            def.hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                when (def.type) {
                    SettingType.BOOL -> Switch(
                        checked = settings.getBool(def.key),
                        onCheckedChange = { settings.setBool(def.key, it); onChanged() },
                    )
                    SettingType.ENUM -> Text(
                        settings.getEnum(def.key),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    SettingType.TIME -> TextButton(onClick = {
                        val minutes = settings.getTimeMinutes(def.key)
                        val listener = TimePickerDialog.OnTimeSetListener { _, h, m ->
                            settings.setTime(def.key, h, m)
                            onChanged()
                        }
                        TimePickerDialog(ctx, listener, minutes / 60, minutes % 60, true).show()
                    }) {
                        Text(settings.timeLabel(def.key))
                    }
                    else -> Text(
                        settings.label(def),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            when (def.type) {
                SettingType.INT, SettingType.FLOAT -> {
                    val min = (def.min ?: 0.0).toFloat()
                    val max = (def.max ?: 1.0).toFloat()
                    var local by remember(def.key) { mutableFloatStateOf(settings.getFloat(def.key)) }
                    Slider(
                        value = local.coerceIn(min, max),
                        onValueChange = { local = it },
                        onValueChangeFinished = {
                            if (def.type == SettingType.INT) settings.setInt(def.key, local.toInt())
                            else settings.setFloat(def.key, local)
                            onChanged()
                        },
                        valueRange = min..max,
                    )
                }
                SettingType.ENUM -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (choice in def.choices) {
                            FilterChip(
                                selected = settings.getEnum(def.key) == choice,
                                onClick = { settings.setEnum(def.key, choice); onChanged() },
                                label = { Text(choice) },
                            )
                        }
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun ServerScreen(runtime: AssistantRuntime, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var pairing by remember { mutableStateOf<PairingCode?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(pairing?.expiresAt) {
        val expires = pairing?.expiresAt ?: return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            if (now >= expires) {
                pairing = null
                break
            }
            delay(1000)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Сервер", style = MaterialTheme.typography.headlineMedium)
        Text(if (runtime.isServerRunning()) "Сервер работает" else "Сервер остановлен",
            style = MaterialTheme.typography.titleMedium)
        Text("Адрес: https://${runtime.boundAddress}:8443")
        Text("TLS: ${if (runtime.tlsFingerprint.isBlank()) "—" else "настроен"}",
            style = MaterialTheme.typography.bodySmall)
        if (runtime.tlsFingerprint.isNotBlank()) {
            Text(
                runtime.tlsFingerprint,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try { runtime.startServer(); message("Сервер запущен.") }
                    catch (e: Throwable) { message("Ошибка: ${e.message}") }
                    finally { busy = false }
                }
            }) { Text("Запустить") }
            OutlinedButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try { runtime.stopServer(); message("Сервер остановлен.") }
                    finally { busy = false }
                }
            }) { Text("Остановить") }
        }
        Spacer(Modifier.height(12.dp))
        Button(onClick = { pairing = runtime.auth.newPairingCode() }) {
            Text(if (pairing == null) "Создать код сопряжения" else "Создать новый код")
        }
        pairing?.let { p ->
            val remaining = ((p.expiresAt - now).coerceAtLeast(0) / 1000).toInt()
            val grouped = p.code.chunked(3).joinToString(" ")
            Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Одноразовый код для клиента", style = MaterialTheme.typography.titleMedium)
                    Text(
                        grouped,
                        style = MaterialTheme.typography.displaySmall.copy(letterSpacing = 6.sp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        if (remaining > 0) "Действует ещё $remaining с • одноразовый" else "Код истёк",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Введите эти 6 цифр в Companion Client. Код действует 2 минуты и сгорает после первого использования.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Для доступа из интернета опубликуйте сервер через HTTPS с публичным сертификатом (Let's Encrypt или reverse proxy). Клиент принимает такой адрес без локального отпечатка; для локального сервера отпечаток подставляется автоматически.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DiagnosticsScreen(api: LocalApi) {
    var data by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try { data = api.diagnostics() } catch (e: Throwable) { error = e.message }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Диагностика", style = MaterialTheme.typography.headlineMedium)
        Text("Технические сведения для разработчика. В диалоге они не показываются.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        val d = data ?: return@Column
        NetworkDiagnosticsCard(api)
        ReasoningProbeCard(api)
        listOf("version", "schemaVersion", "embeddingModel", "processRamMb", "batteryTempC",
            "thermalStatus", "ttsLoaded", "asrLoaded", "speakerLoaded", "serverRunning").forEach { key ->
            val value = d.s(key) ?: return@forEach
            Card(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Row(Modifier.padding(12.dp)) {
                    Text(key, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(value, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun TracesScreen(api: LocalApi) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        error = null
        try { items = api.traces(60) } catch (e: Throwable) { error = friendlyError(e) }
        finally { loading = false }
    }
    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Трассировки", style = MaterialTheme.typography.headlineMedium)
        Text("Метаданные последних запросов: маршрут, модель, reasoning, инструменты, стадии, токены. Текст и секреты не сохраняются.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { scope.launch { reload() } }, enabled = !loading) { Text("Обновить") }
            if (loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        if (items.isEmpty() && !loading) Text("Трассировок пока нет.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        items.forEach { t ->
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("${t.s("route").orEmpty().ifBlank { "—" }} • ${t.s("status").orEmpty()}", style = MaterialTheme.typography.titleSmall)
                    Text("model: ${t.s("model").orEmpty().ifBlank { "—" }} • reasoning: ${t.s("reasoning").orEmpty().ifBlank { "—" }}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("conversation: ${t.s("conversationId").orEmpty().ifBlank { "—" }} • ~${t.s("totalMs").orEmpty()} ms",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("tokens: ${t.s("tokensIn").orEmpty()}/${t.s("tokensOut").orEmpty()} • called: ${arr(t, "toolsCalled")}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("allowed: ${arr(t, "toolsAllowed")}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (arr(t, "refusals").isNotBlank()) Text("refusals: ${arr(t, "refusals")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Text("stages: ${stages(t)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    t.s("error")?.takeIf { it.isNotBlank() }?.let { Text("error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Text("request: ${t.s("requestId").orEmpty()}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun NetworkDiagnosticsCard(api: LocalApi) {
    var data by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    suspend fun load(deep: Boolean) {
        busy = true
        try {
            data = api.networkDiagnostics(deep)
            error = null
        } catch (e: Throwable) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            busy = false
        }
    }
    LaunchedEffect(Unit) { load(false) }
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Сеть, DNS и внешние сервисы", style = MaterialTheme.typography.titleMedium)
            Text("LLM и поиск идут напрямую и не используют системный HTTP-прокси.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { scope.launch { load(false) } }, enabled = !busy) {
                    Text("Обновить")
                }
                Button(onClick = { scope.launch { load(true) } }, enabled = !busy) {
                    Text(if (busy) "Проверяю…" else "Проверить сеть")
                }
            }
            val d = data ?: return@Column
            @Composable
            fun line(label: String, value: String) {
                val clean = value.replace("null", "").replace(Regex("\\s+"), " ").trim()
                if (clean.isNotBlank() && clean != "=") {
                    Text("$label: $clean", style = MaterialTheme.typography.bodySmall)
                }
            }
            line("Транспорт", "${d.s("transport")} • validated=${d.s("validated")} • интернет=${d.s("internet")}")
            line("Интерфейс", d.s("interface").orEmpty())
            line("DNS", d.s("dnsServers").orEmpty().ifBlank { "—" })
            line("Private DNS", "${d.s("privateDnsMode")} • active=${d.s("privateDnsActive")} • ${d.s("privateDnsSpecifier")}")
            line("HTTP-прокси системы", d.s("httpProxy").orEmpty().ifBlank { "off" })
            line("VPN", "active=${d.s("vpnActive")} • ${d.s("vpnNetworks")}")
            line("DNS-проверка", "ok=${d.s("dnsProbeOk")} • ${d.s("dnsProbeMs")} ms • ${d.s("dnsProbeAddresses")} ${d.s("dnsProbeError")}")
            line("HTTPS-проверка", "ok=${d.s("httpsProbeOk")} • status=${d.s("httpsStatus")} • ${d.s("httpsProbeMs")} ms ${d.s("httpsProbeError")}")
            line("Поиск (сеть)", "ok=${d.s("searchProbeOk")} • status=${d.s("searchProbeStatus")} • ${d.s("searchProbeMs")} ms ${d.s("searchProbeError")}")
            line("LLM", "${d.s("llmModel")} • configured=${d.s("llmConfigured")} • ${d.s("llmState")} ${d.s("llmLastError")}")
            line("Поиск", "${d.s("searchDefault")} (${d.s("searchDefaultType")}) • fallback ${d.s("searchFallback")} (${d.s("searchFallbackType")})")
            line("Последний поиск", "ok=${d.s("lastSearchOk")} • ${d.s("lastSearchMs")} ms • ${d.s("lastSearchProvider")} ${d.s("lastSearchError")}")
            if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ReasoningProbeCard(api: LocalApi) {
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<JsonArray?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Проверка reasoning провайдера", style = MaterialTheme.typography.titleMedium)
            Text("Четыре реальных коротких запроса: off / low / medium / high. Профиль и ключ не меняются.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            rows = api.reasoningProbe()
                        } catch (e: Throwable) {
                            error = friendlyError(e)
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Проверяю… (4 запроса)" else "Проверить reasoning") }
            rows?.forEach { el ->
                val o = el.jsonObject
                Text(
                    "${o.s("mode")}: ok=${o.s("ok")} • first=${o.s("firstTokenMs")} ms • " +
                        "total=${o.s("totalMs")} ms • tokens ${o.s("tokensIn")}/${o.s("tokensOut")} • " +
                        "reasoningChars=${o.s("reasoningChars")}",
                    style = MaterialTheme.typography.bodySmall,
                )
                o.s("text")?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                }
                o.s("error")?.takeIf { it.isNotBlank() }?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        }
    }
}

private fun arr(o: JsonObject, key: String): String =
    o[key]?.let { el -> runCatching { el.jsonArray.joinToString(", ") { it.jsonPrimitive.content } }.getOrDefault("") }.orEmpty()

private fun stages(o: JsonObject): String =
    o["stages"]?.let { el ->
        runCatching {
            el.jsonArray.joinToString(", ") {
                val x = it.jsonObject
                "${x.s("name").orEmpty()}@${x.s("ms").orEmpty()}ms"
            }
        }.getOrDefault("")
    }.orEmpty()

@Composable
private fun WakeSettingsScreen(runtime: AssistantRuntime, message: (String) -> Unit) {
    val context = LocalContext.current
    val settings = runtime.settings
    val scope = rememberCoroutineScope()
    val wake by runtime.wakeState.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    var phrases by remember { mutableStateOf(settings.wakePhrases().joinToString(", ")) }
    var recording by remember { mutableStateOf(false) }
    var testBusy by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    val captureSource = wakeAudioSource(settings.getEnum("wake_source"))
    val capture = remember(captureSource) { VoiceCapture(context, captureSource) }
    val hasTemplates = remember(refresh) {
        runCatching { runtime.store.speakerTemplates().isNotEmpty() }.getOrDefault(false)
    }

    fun refreshService() {
        runCatching {
            context.startService(Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_WAKE_REFRESH))
        }
    }

    fun stopWakeService() {
        runCatching {
            context.startService(Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_WAKE_STOP))
        }
    }

    fun startWakeService() {
        if (!settings.getBool("wake_enabled")) return
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AssistantService::class.java)
                    .setAction(AssistantService.ACTION_WAKE_START),
            )
        }
    }

    fun runTest(wav: ByteArray) {
        testBusy = true
        testResult = null
        scope.launch {
            val res = runCatching {
                withContext(Dispatchers.Default) {
                    val vr = runtime.speech.transcribeWav(wav)
                    val match = WakeMatcher { runtime.settings.wakePhrases() }
                        .match(vr.transcript, runtime.settings.getFloat("wake_phrase_threshold"))
                    val identity = vr.identity
                    buildString {
                        appendLine("Транскрипт: ${vr.transcript.ifBlank { "—" }}")
                        appendLine("Фраза: ${if (match.matched) "да" else "нет"} • score ${"%.2f".format(match.score)}")
                        if (match.command.isNotBlank()) appendLine("Команда: ${match.command}")
                        appendLine("Голос: ${identity.status.name} • userId=${identity.userId ?: "—"}")
                        appendLine("ID score ${"%.3f".format(identity.bestScore)} • margin ${"%.3f".format(identity.margin)}")
                        append("Тайминги: ${vr.timings.entries.joinToString(", ") { "${it.key}=${"%.0f".format(it.value)}" }}")
                    }
                }
            }
            testBusy = false
            testResult = res.getOrElse { "Ошибка: ${it.message ?: it.javaClass.simpleName}" }
            startWakeService()
        }
    }

    LaunchedEffect(recording) {
        if (recording) {
            delay(5_000)
            if (recording) {
                recording = false
                val wav = capture.stop()
                if (wav == null) testResult = "Не удалось записать звук"
                else runTest(wav)
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { capture.cancel() }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Голосовая активация", style = MaterialTheme.typography.headlineMedium)
        Text(
            AppLanguage.t(
                "Афина слушает только на дашборде. Незнакомый голос не получает сигнал и ответ. " +
                    "Аудио живёт только в памяти и не пишется на диск.",
                "Afina listens only on the dashboard. An unknown voice gets no signal and no answer. " +
                    "Audio lives only in memory and is never written to disk.",
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Включить активацию", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "После включения вернитесь на дашборд: микрофонный FGS стартует только из видимой активности.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.getBool("wake_enabled"),
                    onCheckedChange = {
                        settings.setBool("wake_enabled", it)
                        refresh++
                        if (it) {
                            runCatching {
                                ContextCompat.startForegroundService(
                                    context,
                                    Intent(context, AssistantService::class.java)
                                        .setAction(AssistantService.ACTION_WAKE_START),
                                )
                            }
                            message("Активация включена")
                        } else {
                            runCatching {
                                context.startService(Intent(context, AssistantService::class.java)
                                    .setAction(AssistantService.ACTION_WAKE_STOP))
                            }
                            message("Активация выключена")
                        }
                    },
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Фразы активации", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = phrases,
                    onValueChange = { phrases = it },
                    label = { Text("Через запятую") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    maxLines = 3,
                )
                Button(onClick = {
                    settings.setWakePhrases(phrases.split(","))
                    phrases = settings.wakePhrases().joinToString(", ")
                    message("Фразы сохранены")
                }) { Text("Сохранить фразы") }
            }
        }

        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (settings.getBool("wake_mute")) "Микрофон выключен" else "Микрофон слушает",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (settings.getBool("wake_mute")) {
                            "Переключатель сейчас в положении «выключено». Включите его, чтобы Афина слышала."
                        } else {
                            "AudioRecord открыт. Переключатель выключает микрофон полностью."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = !settings.getBool("wake_mute"),
                    onCheckedChange = {
                        settings.setBool("wake_mute", !it)
                        refreshService()
                        refresh++
                    },
                )
            }
        }

        if (settings.getBool("wake_strict_voice") && !hasTemplates) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Нет зарегистрированных голосов. Строгий режим не даст ответа: сначала запишите голос в разделе «Голос».",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Spacer(Modifier.height(12.dp))
        Button(
            onClick = {
                if (recording) {
                    recording = false
                    val wav = capture.stop()
                    if (wav != null) runTest(wav)
                } else {
                    testResult = null
                    scope.launch {
                        stopWakeService()
                        delay(300)
                        if (capture.start()) recording = true else testResult = "Нет доступа к микрофону"
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !testBusy,
        ) {
            Text(if (recording) "Остановить и проверить" else "Записать 5 секунд и проверить")
        }
        if (testBusy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        testResult?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "${AppLanguage.t("Триггеров", "Triggers")}: ${wake.triggers} • " +
                "${AppLanguage.t("отказов фразы", "phrase rejects")}: ${wake.phraseRejects} • " +
                "${AppLanguage.t("отказов голоса", "voice rejects")}: ${wake.voiceRejects} • " +
                "${AppLanguage.t("ошибок", "errors")}: ${wake.errors}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "${AppLanguage.t("Состояние", "State")}: ${wake.state.name} • " +
                "${AppLanguage.t("последняя фраза", "last phrase")}: ${wake.lastPhrase.ifBlank { "—" }} • " +
                "score ${String.format(AppLanguage.locale(), "%.2f", wake.lastScore)} • " +
                "${AppLanguage.t("голос", "voice")} ${wake.lastIdentity.ifBlank { "—" }} " +
                "(${String.format(AppLanguage.locale(), "%.3f", wake.lastIdentityScore)}, " +
                "margin ${String.format(AppLanguage.locale(), "%.3f", wake.lastIdentityMargin)}) • " +
                "${AppLanguage.t("ответ", "response")} " +
                "${String.format(AppLanguage.locale(), "%.0f", wake.lastLatencyMs)} " +
                AppLanguage.t("мс", "ms"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(12.dp))
        Text("Тонкая настройка", style = MaterialTheme.typography.titleSmall)
        key(refresh) {
            for (def in settings.group(SettingGroup.WAKE).filter {
                it.key !in setOf("wake_enabled", "wake_phrases", "wake_mute")
            }) {
                SettingRow(def, settings) {
                    refresh++
                    refreshService()
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}
