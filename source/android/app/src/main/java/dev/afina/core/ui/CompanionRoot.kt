@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.afina.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import android.content.Intent
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.LocalApi
import dev.afina.core.security.PairingCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private sealed interface BootState {
    data object Loading : BootState
    data object Onboarding : BootState
    data object Login : BootState
    data object Ready : BootState
    data object ServerUnavailable : BootState
}

@Composable
fun CompanionRoot(
    runtime: AssistantRuntime,
    api: LocalApi,
    confirmDevice: (() -> Unit) -> Unit,
    onRequestMic: () -> Unit,
    forceOnboarding: Boolean = false,
    initialTab: Int = 0,
    initialPage: String? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val serverState by runtime.serverState.collectAsState()
    var boot by remember { mutableStateOf<BootState>(if (forceOnboarding) BootState.Onboarding else BootState.Loading) }
    var tab by remember { mutableIntStateOf(initialTab) }
    var bootAttempt by remember { mutableIntStateOf(0) }
    var settingsPage by remember { mutableStateOf<String?>(initialPage) }
    var journalCommand by remember { mutableStateOf<String?>(null) }

    fun message(text: String) {
        scope.launch { snackbar.showSnackbar(text) }
    }

    LaunchedEffect(bootAttempt) {
        if (forceOnboarding) return@LaunchedEffect
        var serverOk = false
        for (attempt in 0 until 15) {
            try {
                api.status()
                serverOk = true
                break
            } catch (_: Throwable) {
                delay(700)
            }
        }
        boot = when {
            !runtime.hasAdmin() -> BootState.Onboarding
            !serverOk -> BootState.ServerUnavailable
            runtime.userToken() == null -> BootState.Login
            api.validateUserSession() -> BootState.Ready
            else -> BootState.Login
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (boot) {
                BootState.Loading -> LoadingScreen()
                BootState.Onboarding -> OnboardingScreen(
                    runtime = runtime,
                    api = api,
                    onRequestMic = onRequestMic,
                    onDone = {
                        runtime.setAccessLocked(false, "onboarding")
                        boot = BootState.Ready
                        context.syncWake()
                    },
                    message = ::message,
                )
                BootState.Login -> LoginScreen(
                    runtime = runtime,
                    api = api,
                    confirmDevice = confirmDevice,
                    onLoggedIn = {
                        runtime.setAccessLocked(false, "login")
                        tab = initialTab
                        boot = BootState.Ready
                    },
                    message = ::message,
                )
                BootState.Ready -> MainShell(
                    runtime = runtime,
                    api = api,
                    tab = tab,
                    onTab = { tab = it },
                    settingsPage = settingsPage,
                    onSettingsPage = { settingsPage = it },
                    journalCommand = journalCommand,
                    onJournalCommand = { journalCommand = it },
                    onRequestMic = onRequestMic,
                    message = ::message,
                    onLogout = {
                        runtime.clearUserToken()
                        runtime.tokens.remove("strong_token")
                        settingsPage = null
                        journalCommand = null
                        tab = 0
                        boot = BootState.Login
                    },
                )
                BootState.ServerUnavailable -> ServerUnavailableScreen(
                    onRetry = { boot = BootState.Loading; bootAttempt++ },
                    onLogin = { boot = BootState.Login },
                )
            }
            if (boot == BootState.Ready && serverState.locked) {
                AccessLockOverlay(runtime)
            }
        }
    }
}

@Composable
private fun LoadingScreen() {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text("Компаньон", style = MaterialTheme.typography.headlineMedium)
        Text("Проверяю состояние сервера…", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ServerUnavailableScreen(onRetry: () -> Unit, onLogin: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Сервер временно недоступен", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text("Телефон не отвечает. Подождите несколько секунд и повторите попытку.")
        Spacer(Modifier.height(20.dp))
        Button(onClick = onRetry) { Text("Повторить") }
        TextButton(onClick = onLogin) { Text("Перейти ко входу") }
    }
}

@Composable
private fun MainShell(
    runtime: AssistantRuntime,
    api: LocalApi,
    tab: Int,
    onTab: (Int) -> Unit,
    settingsPage: String?,
    onSettingsPage: (String?) -> Unit,
    journalCommand: String?,
    onJournalCommand: (String?) -> Unit,
    onRequestMic: () -> Unit,
    message: (String) -> Unit,
    onLogout: () -> Unit,
) {
    if (settingsPage != null) {
        BackHandler { onSettingsPage(null) }
        SettingsDetailScreen(
            page = settingsPage,
            runtime = runtime,
            api = api,
            onBack = { onSettingsPage(null) },
            onLogout = onLogout,
            onRequestMic = onRequestMic,
            message = message,
            onNavigate = { onSettingsPage(it) },
        )
        return
    }
    val context = LocalContext.current
    val sectionTitles = listOf("Обзор сервера", "Устройства и доступ", "Возможности и настройки", "Журнал команд", "Афина рядом")
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Афина", style = MaterialTheme.typography.titleLarge)
                        Text(
                            sectionTitles.getOrElse(tab) { "Панель управления" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        context.startActivity(Intent(context, DashboardActivity::class.java))
                    }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Дашборд")
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { onTab(0) },
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text("Обзор") },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { onTab(1) },
                    icon = { Icon(Icons.Default.Phone, contentDescription = null) },
                    label = { Text("Устройства") },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { onTab(2) },
                    icon = { Icon(Icons.Default.Build, contentDescription = null) },
                    label = { Text("Возможности") },
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { onTab(3) },
                    icon = { Icon(Icons.Default.List, contentDescription = null) },
                    label = { Text("Журнал") },
                )
                NavigationBarItem(
                    selected = tab == 4,
                    onClick = { onTab(4) },
                    icon = { Icon(Icons.Default.Favorite, contentDescription = null) },
                    label = { Text("Афина") },
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                0 -> OverviewScreen(
                    runtime = runtime,
                    api = api,
                    onOpenPage = onSettingsPage,
                    onOpenDevices = { onTab(1) },
                    onOpenJournal = { onTab(3) },
                    onOpenCommand = { id ->
                        onJournalCommand(id)
                        onTab(3)
                    },
                )
                1 -> DevicesScreen(runtime, api, message)
                2 -> CapabilitiesScreen(api, onSettingsPage, message)
                4 -> PresenceScreen(runtime)
                else -> JournalScreen(
                    api = api,
                    message = message,
                    selectedId = journalCommand,
                    onSelect = onJournalCommand,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ onboarding

@Composable
private fun OnboardingScreen(
    runtime: AssistantRuntime,
    api: LocalApi,
    onRequestMic: () -> Unit,
    onDone: () -> Unit,
    message: (String) -> Unit,
) {
    var step by remember { mutableIntStateOf(0) }
    var pairing by remember { mutableStateOf<PairingCode?>(null) }
    val titles = listOf(
        "Добро пожаловать",
        "Проверка сервера",
        "Первый владелец",
        "Первый клиент",
        "Голос",
        "Языковая модель",
        "Проверка",
        "Готово",
    )
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Настройка • ${step + 1}/${titles.size}") },
                navigationIcon = {
                    if (step > 0) TextButton(onClick = { step-- }) { Text("Назад") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(titles[step], style = MaterialTheme.typography.headlineMedium)
            when (step) {
                0 -> {
                    Text("Сервер Афины работает на этом телефоне. История и ключи хранятся на устройстве. Для облачных ответов текст запроса отправляется выбранному провайдеру.")
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Что будет дальше", style = MaterialTheme.typography.titleMedium)
                            Text("• создадим владельца устройства;")
                            Text("• проверим сервер и языковую модель;")
                            Text("• при желании запишем голос;")
                            Text("• откроем первый диалог.")
                        }
                    }
                    Button(onClick = { step++ }, Modifier.fillMaxWidth()) { Text("Начать") }
                }
                1 -> {
                    Text("Сервер и локальные команды работают без интернета. При первой установке речевые модели скачиваются автоматически.")
                    val running = runtime.isServerRunning()
                    Card {
                        Column(Modifier.padding(16.dp)) {
                            Text(if (running) "Сервер работает" else "Сервер ещё запускается", style = MaterialTheme.typography.titleMedium)
                            Text("Адрес: ${runtime.boundAddress}:8443")
                        }
                    }
                    SpeechSetupCard(runtime, showReady = true)
                    Button(onClick = { step++ }, Modifier.fillMaxWidth()) { Text("Продолжить") }
                }
                2 -> OwnerForm(
                    runtime = runtime,
                    onCreated = {
                        message("Владелец создан. Добро пожаловать!")
                        step++
                    },
                    onCancel = { step = 1 },
                )
                3 -> {
                    Text("Подключите Windows или Android-клиент к этому серверу по адресу и одноразовому коду.")
                    Text("Адрес: ${runtime.boundAddress}:8443", style = MaterialTheme.typography.bodyMedium)
                    Button(
                        onClick = { pairing = runtime.auth.newPairingCode() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Создать код сопряжения") }
                    pairing?.let { p ->
                        Text(
                            p.code.chunked(3).joinToString(" "),
                            style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            "Введите код в клиенте. Он действует две минуты.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = { step++ }, Modifier.fillMaxWidth()) { Text("Подключить позже") }
                }
                4 -> {
                    Text("Когда модели будут готовы, скажите «Афина, который час». Голосовая активация включена по умолчанию.")
                    Text("Режим «Только знакомые голоса» можно включить после записи образцов в разделе «Возможности».")
                    Button(onClick = onRequestMic, Modifier.fillMaxWidth()) { Text("Разрешить микрофон") }
                    OutlinedButton(onClick = { step++ }, Modifier.fillMaxWidth()) { Text("Продолжить") }
                }
                5 -> {
                    Text("Для первого разговора выбран Kilo Auto Free. Ключ для него не нужен.")
                    Text("Если шлюз недоступен, проверьте сеть или выберите другой профиль в разделе «Языковые модели».")
                    Button(onClick = { step++ }, Modifier.fillMaxWidth()) { Text("Продолжить") }
                }
                6 -> {
                    Text("Откройте «Проверку команды» и отправьте сообщение. Микрофон станет доступен после загрузки моделей.")
                    Button(onClick = { step++ }, Modifier.fillMaxWidth()) { Text("Продолжить") }
                }
                else -> {
                    Text("Настройка завершена.")
                    Button(onClick = {
                        runtime.store.setSetting("onboarding_done", "1")
                        onDone()
                    }, Modifier.fillMaxWidth()) { Text("Открыть диалог") }
                }
            }
        }
    }
}

@Composable
private fun OwnerForm(runtime: AssistantRuntime, onCreated: () -> Unit, onCancel: () -> Unit) {
    var userId by remember { mutableStateOf("owner") }
    var name by remember { mutableStateOf("Владелец") }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Text("Создайте учётную запись владельца. Она создаётся только на этом телефоне.")
    OutlinedTextField(userId, { userId = it }, label = { Text("Имя пользователя") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(name, { name = it }, label = { Text("Как вас называть") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(password, { password = it }, label = { Text("Пароль (минимум 8 символов)") },
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(confirm, { confirm = it }, label = { Text("Повторите пароль") },
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        singleLine = true, modifier = Modifier.fillMaxWidth())
    if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
    Button(
        enabled = !busy,
        onClick = {
            error = null
            if (password != confirm) { error = "Пароли не совпадают."; return@Button }
            busy = true
            scope.launch {
                try {
                    runtime.createFirstOwner(userId.trim(), name.trim(), password)
                    onCreated()
                } catch (e: Throwable) {
                    error = friendlyError(e)
                } finally { busy = false }
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Создать владельца")
    }
    TextButton(onClick = onCancel) { Text("Назад") }
}

// ----------------------------------------------------------------------- login

@Composable
private fun LoginScreen(
    runtime: AssistantRuntime,
    api: LocalApi,
    confirmDevice: (() -> Unit) -> Unit,
    onLoggedIn: () -> Unit,
    message: (String) -> Unit,
) {
    val admin = runtime.adminUser()
    var userId by remember { mutableStateOf(admin?.userId ?: "admin") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var resetMode by remember { mutableStateOf(false) }
    var newPassword by remember { mutableStateOf("") }
    var newConfirm by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf<PairingCode?>(null) }
    val scope = rememberCoroutineScope()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Компаньон", style = MaterialTheme.typography.headlineLarge)
        Text(if (admin != null) "Войдите в учётную запись владельца" else "Вход", style = MaterialTheme.typography.titleMedium)
        if (resetMode) {
            Text("Восстановление доступа возможно только на этом телефоне.")
            Text("Если на телефоне настроен экранный замок, Android попросит подтвердить личность.")
            OutlinedTextField(newPassword, { newPassword = it }, label = { Text("Новый пароль") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(newConfirm, { newConfirm = it }, label = { Text("Повторите пароль") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
            if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
            Button(
                enabled = !busy,
                onClick = {
                    error = null
                    if (newPassword != newConfirm) { error = "Пароли не совпадают."; return@Button }
                    busy = true
                    confirmDevice {
                        scope.launch {
                            try {
                                runtime.recoverAdminPassword(newPassword)
                                message("Доступ восстановлен.")
                                onLoggedIn()
                            } catch (e: Throwable) {
                                error = e.message ?: "Не удалось восстановить доступ."
                            } finally { busy = false }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (busy) "Проверяю…" else "Восстановить доступ") }
            TextButton(onClick = { resetMode = false; error = null }) { Text("Вернуться ко входу") }
        } else {
            OutlinedTextField(userId, { userId = it }, label = { Text("Пользователь") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Пароль") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true, modifier = Modifier.fillMaxWidth())
            if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
            Button(
                enabled = !busy,
                onClick = {
                    error = null; busy = true
                    scope.launch {
                        try {
                            val r = api.login(userId.trim(), password)
                            api.storeLogin(r)
                            message("Вход выполнен: ${r.userId}")
                            onLoggedIn()
                        } catch (e: Throwable) {
                            error = friendlyError(e)
                        } finally { busy = false }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Войти")
            }
            TextButton(onClick = { resetMode = true; error = null }) { Text("Забыли пароль? Восстановить на этом телефоне") }
            if (admin != null) Text("Владелец: ${admin.displayName} (${admin.userId})", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = { pairing = runtime.auth.newPairingCode() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Сопрячь новый клиент") }
            Text(
                "Быстрое сопряжение без входа администратора: одноразовый код на 2 минуты.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    pairing?.let { p ->
        val grouped = p.code.chunked(3).joinToString(" ")
        AlertDialog(
            onDismissRequest = { pairing = null },
            title = { Text("Код сопряжения") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        grouped,
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text("Введите эти 6 цифр в Companion Client. Код одноразовый и действует 2 минуты.")
                }
            },
            confirmButton = { TextButton(onClick = { pairing = null }) { Text("Готово") } },
        )
    }
}
