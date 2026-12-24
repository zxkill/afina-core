@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package dev.afina.core.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.LocalApi
import dev.afina.core.dashboard.CapabilityAction
import dev.afina.core.dashboard.CapabilityActionMatch
import dev.afina.core.dashboard.CapabilityCatalog
import dev.afina.core.dashboard.CapabilityModule
import dev.afina.core.dashboard.CapabilityPins
import dev.afina.core.dashboard.CapabilitySearch
import dev.afina.core.dashboard.CapabilityService
import dev.afina.core.dashboard.CoreCapability
import dev.afina.core.dashboard.QuickAccessPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Internal pages reachable from the quick-access hub. */
sealed interface QuickRoute {
    data object All : QuickRoute
    data class ModuleInfo(val moduleId: String, val focusTool: String? = null) : QuickRoute
    data class ModulePanels(val moduleId: String, val panelId: String? = null) : QuickRoute
    data class Chat(val draft: String = "") : QuickRoute
    data object Journal : QuickRoute
    data object Widgets : QuickRoute
    data class Settings(val page: String? = null) : QuickRoute
    data object Phone : QuickRoute
    data object Presence : QuickRoute
}

private val PinAmber = Color(0xFFC9A45E)

private fun coreIcon(core: CoreCapability): ImageVector = when (core) {
    CoreCapability.JOURNAL -> Icons.Default.List
    CoreCapability.WIDGETS -> Icons.Default.Home
    CoreCapability.SETTINGS -> Icons.Default.Settings
    CoreCapability.PHONE -> Icons.Default.Phone
}

private fun coreRoute(core: CoreCapability): QuickRoute = when (core) {
    CoreCapability.JOURNAL -> QuickRoute.Journal
    CoreCapability.WIDGETS -> QuickRoute.Widgets
    CoreCapability.SETTINGS -> QuickRoute.Settings()
    CoreCapability.PHONE -> QuickRoute.Phone
}

private fun moduleRoute(
    module: CapabilityModule,
    panelId: String? = null,
    focusAction: CapabilityAction? = null,
): QuickRoute =
    if (module.panels.isNotEmpty()) {
        QuickRoute.ModulePanels(
            moduleId = module.moduleId,
            panelId = panelId ?: module.panels.firstOrNull()?.panelId,
        )
    } else {
        QuickRoute.ModuleInfo(module.moduleId, focusTool = focusAction?.toolName)
    }

private fun actionsCountLabel(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    return when {
        mod100 in 11..14 -> "$count действий"
        mod10 == 1 -> "$count действие"
        mod10 in 2..4 -> "$count действия"
        else -> "$count действий"
    }
}

@Composable
private fun PinIconButton(
    pinned: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(onClick = onToggle, modifier = modifier.size(38.dp)) {
        Icon(
            Icons.Default.Star,
            contentDescription = if (pinned) "Открепить с экрана «Сейчас»" else "Закрепить на экране «Сейчас»",
            tint = if (pinned) PinAmber else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        )
    }
}

private fun QuickRoute.requiresSession(): Boolean = when (this) {
    is QuickRoute.Chat,
    QuickRoute.Journal,
    is QuickRoute.Settings,
    QuickRoute.Presence,
    -> true
    else -> false
}

private fun QuickRoute.loginReason(): String = when (this) {
    is QuickRoute.Chat -> "Чат с Афиной открывается после входа в учётную запись."
    QuickRoute.Journal -> "Журнал команд доступен после входа в учётную запись."
    is QuickRoute.Settings -> "Настройки открываются после входа в учётную запись."
    QuickRoute.Presence -> "Образ и присутствие Афины доступны после входа в учётную запись."
    else -> "Для этого раздела нужна активная учётная запись."
}

private fun QuickRoute.titleForGate(): String = when (this) {
    QuickRoute.All -> "Все возможности"
    is QuickRoute.ModuleInfo -> "Модуль"
    is QuickRoute.ModulePanels -> "Панель модуля"
    is QuickRoute.Chat -> "Чат"
    QuickRoute.Journal -> "Журнал"
    QuickRoute.Widgets -> "Виджеты"
    is QuickRoute.Settings -> "Настройки"
    QuickRoute.Phone -> "Функции телефона"
    QuickRoute.Presence -> "Афина"
}

/**
 * Shared quick-access navigator for the dashboard and the main app. It keeps
 * every sub-page in one Activity so Back returns to the real previous screen:
 * hub -> module/panel/settings/chat, and back again. It never starts listening
 * or executes tools on its own; opening a chat only pre-fills an editable
 * draft, and opening a module panel is an explicit tap.
 *
 * In the main app the signed-in user is mandatory. The unlocked local desk
 * dashboard may use AssistantRuntime.localOwnerPrincipal for local manifest,
 * panel and widget metadata (the standard local-owner rule), but API-backed
 * pages still show a direct "Войти" gate instead of an empty screen.
 */
@Composable
fun QuickAccessHost(
    runtime: AssistantRuntime,
    api: LocalApi,
    initialRoute: QuickRoute = QuickRoute.All,
    onExit: () -> Unit,
    onRequestMic: () -> Unit,
    message: (String) -> Unit,
    onLogout: (() -> Unit)? = null,
    onLogin: (() -> Unit)? = null,
    useLocalOwnerContext: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val stack = remember { mutableStateListOf<QuickRoute>(initialRoute) }
    val currentRoute = stack.lastOrNull() ?: initialRoute
    val serverState by runtime.serverState.collectAsState()
    val accessLocked by runtime.accessLocked.collectAsState()
    val locked = serverState.locked || accessLocked || runtime.isEffectivelyLocked()
    val sessionUserId = runtime.currentUser()?.userId
    val localOwnerUserId = if (
        sessionUserId == null && useLocalOwnerContext && !locked
    ) {
        runtime.localOwnerPrincipal()?.userId
    } else {
        null
    }
    val userId = QuickAccessPolicy.userId(
        sessionUserId = sessionUserId,
        localOwnerUserId = localOwnerUserId,
        allowLocalOwnerContext = useLocalOwnerContext,
        locked = locked,
    )
    val hasSession = sessionUserId != null

    var allQuery by rememberSaveable { mutableStateOf("") }
    val allScroll = rememberScrollState()

    fun push(route: QuickRoute) {
        if (route != stack.lastOrNull()) stack.add(route)
    }

    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else onExit()
    }

    BackHandler { back() }

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (locked) {
            LockedQuickAccessScreen(onBack = ::back)
            return@Surface
        }

        val route = currentRoute
        if (route == QuickRoute.All && userId == null) {
            LoginRequiredScreen(
                title = "Все возможности",
                reason = "Сессия входа истекла, а локальный контекст владельца недоступен. Войдите, чтобы открыть возможности.",
                onBack = ::back,
                onLogin = onLogin,
            )
            return@Surface
        }
        if (route !is QuickRoute.Phone && userId == null) {
            LoginRequiredScreen(
                title = route.titleForGate(),
                reason = route.loginReason(),
                onBack = ::back,
                onLogin = onLogin,
            )
            return@Surface
        }
        if (!hasSession && route.requiresSession()) {
            LoginRequiredScreen(
                title = route.titleForGate(),
                reason = route.loginReason(),
                onBack = ::back,
                onLogin = onLogin,
            )
            return@Surface
        }

        val scope = rememberCoroutineScope()
        val service = remember(runtime) { CapabilityService(runtime) }
        var catalog by remember { mutableStateOf<List<CapabilityModule>>(emptyList()) }
        var catalogLoaded by remember { mutableStateOf(false) }
        var loadingCatalog by remember { mutableStateOf(false) }
        var pins by remember { mutableStateOf<List<String>>(emptyList()) }
        var reloadKey by remember { mutableIntStateOf(0) }
        val pinMutex = remember { Mutex() }

        LaunchedEffect(userId, locked, reloadKey) {
            pins = if (userId != null && !locked) {
                withContext(Dispatchers.IO) { runtime.dashboard.pinnedCapabilities(userId) }
            } else {
                emptyList()
            }
        }

        val needsCatalog = currentRoute == QuickRoute.All ||
            currentRoute is QuickRoute.ModuleInfo ||
            currentRoute is QuickRoute.ModulePanels
        LaunchedEffect(userId, locked, currentRoute, reloadKey, needsCatalog) {
            if (!needsCatalog) return@LaunchedEffect
            if (locked || userId == null) {
                catalog = emptyList()
                catalogLoaded = true
                loadingCatalog = false
                return@LaunchedEffect
            }
            loadingCatalog = true
            val loaded = withContext(Dispatchers.IO) { service.modules(userId) }
            catalog = loaded
            catalogLoaded = true
            loadingCatalog = false
        }

        fun togglePin(pinId: String) {
            val uid = userId ?: return
            pins = CapabilityPins.toggle(pins, pinId)
            scope.launch {
                pinMutex.withLock {
                    val snapshot = pins
                    withContext(Dispatchers.IO) {
                        runtime.dashboard.setPinnedCapabilities(uid, snapshot)
                    }
                }
            }
        }

        when (val activeRoute = currentRoute) {
            QuickRoute.All -> AllCapabilitiesRoute(
                runtime = runtime,
                userId = userId,
                sessionExpired = !hasSession,
                query = allQuery,
                onQueryChange = { allQuery = it },
                scrollState = allScroll,
                catalog = catalog,
                catalogLoaded = catalogLoaded,
                loadingCatalog = loadingCatalog,
                pins = pins,
                onBack = ::back,
                onRefresh = { reloadKey++ },
                onOpenRoute = ::push,
                onTogglePin = ::togglePin,
                onLogin = onLogin,
            )

            is QuickRoute.ModuleInfo -> {
                val module = catalog.firstOrNull { it.moduleId == activeRoute.moduleId }
                ModuleInfoRoute(
                    runtime = runtime,
                    userId = userId,
                    module = module,
                    catalogLoaded = catalogLoaded,
                    focusTool = activeRoute.focusTool,
                    pinned = module != null && CapabilityPins.modulePinId(module.moduleId) in pins,
                    onBack = ::back,
                    onTogglePin = { module?.let { togglePin(CapabilityPins.modulePinId(it.moduleId)) } },
                    onOpenChat = { draft -> push(QuickRoute.Chat(draft)) },
                    onOpenRoute = ::push,
                )
            }

            is QuickRoute.ModulePanels -> ModulePanelsScreen(
                runtime = runtime,
                initialModuleId = activeRoute.moduleId,
                initialPanelId = activeRoute.panelId,
                userIdOverride = userId,
                onBack = ::back,
                onOpenModuleSettings = { push(QuickRoute.Settings("integrations")) },
            )

            is QuickRoute.Chat -> Column(Modifier.fillMaxSize()) {
                QuickTopBar(
                    title = if (activeRoute.draft.isBlank()) "Чат" else "Чат с Афиной",
                    onBack = ::back,
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    ChatScreen(
                        runtime = runtime,
                        api = api,
                        onRequestMic = onRequestMic,
                        message = message,
                        initialDraft = activeRoute.draft,
                    )
                }
            }

            QuickRoute.Journal -> JournalRoute(api, message, onBack = ::back)

            QuickRoute.Widgets -> Column(Modifier.fillMaxSize()) {
                QuickTopBar("Виджеты", onBack = ::back)
                if (userId == null) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                        LoginRequiredScreenInline(
                            reason = "Войдите, чтобы открыть виджеты.",
                            onBack = ::back,
                            onLogin = onLogin,
                        )
                    }
                } else {
                    DashboardWidgets(
                        runtime = runtime,
                        userId = userId,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        onOpenPage = { page ->
                            push(
                                when (page) {
                                    "journal" -> QuickRoute.Journal
                                    "chat" -> QuickRoute.Chat()
                                    else -> QuickRoute.Settings(page)
                                },
                            )
                        },
                    )
                }
            }

            is QuickRoute.Settings -> SettingsRoute(
                runtime = runtime,
                api = api,
                route = activeRoute,
                onBack = ::back,
                onLogout = onLogout,
                onRequestMic = onRequestMic,
                message = message,
                onOpenRoute = ::push,
            )

            QuickRoute.Phone -> Column(Modifier.fillMaxSize()) {
                QuickTopBar("Функции телефона", onBack = ::back)
                Box(Modifier.weight(1f).fillMaxWidth()) { PhonePermissionsScreen() }
            }

            QuickRoute.Presence -> PresenceScreen(runtime = runtime, onBack = ::back)
        }
    }
}

@Composable
private fun LoginRequiredScreen(
    title: String,
    reason: String,
    onBack: () -> Unit,
    onLogin: (() -> Unit)?,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        QuickTopBar(title, onBack = onBack)
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            LoginRequiredCard(reason = reason, onBack = onBack, onLogin = onLogin)
        }
    }
}

@Composable
private fun LoginRequiredScreenInline(
    reason: String,
    onBack: () -> Unit,
    onLogin: (() -> Unit)?,
) {
    LoginRequiredCard(reason = reason, onBack = onBack, onLogin = onLogin)
}

@Composable
private fun LoginRequiredCard(
    reason: String,
    onBack: () -> Unit,
    onLogin: (() -> Unit)?,
) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Нужен вход",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                reason,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = { onLogin?.invoke() },
                enabled = onLogin != null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Text("Войти")
            }
            TextButton(onClick = onBack) { Text("Назад") }
        }
    }
}

// ------------------------------------------------------------------ top bars

@Composable
private fun QuickTopBar(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Назад")
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            titleContentColor = MaterialTheme.colorScheme.onBackground,
            navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
            actionIconContentColor = MaterialTheme.colorScheme.onBackground,
        ),
    )
}

@Composable
private fun LockedQuickAccessScreen(onBack: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
    ) {
        QuickTopBar("Все возможности", onBack = onBack)
        Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
            Text(
                "Афина заблокирована. Разблокируйте её на дашборде, чтобы открыть возможности и личные данные.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

// ------------------------------------------------------------------ hub

@Composable
private fun AllCapabilitiesRoute(
    runtime: AssistantRuntime,
    userId: String?,
    sessionExpired: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    scrollState: ScrollState,
    catalog: List<CapabilityModule>,
    catalogLoaded: Boolean,
    loadingCatalog: Boolean,
    pins: List<String>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenRoute: (QuickRoute) -> Unit,
    onTogglePin: (String) -> Unit,
    onLogin: (() -> Unit)?,
) {
    val search = remember(catalog, query) { CapabilitySearch.search(catalog, query) }
    val coreMatches = remember(query) { CapabilitySearch.searchCore(CoreCapability.entries, query) }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        QuickTopBar(
            title = "Все возможности",
            onBack = onBack,
            actions = {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Default.Refresh, contentDescription = "Обновить список")
                }
            },
        )
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            if (sessionExpired) {
                Card(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    ),
                ) {
                    Column(
                        Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "Сессия входа истекла",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            "Возможности открыты локально для владельца. Для чата, журнала и настроек войдите снова.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = { onLogin?.invoke() },
                            enabled = onLogin != null,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text("Войти")
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            Text(
                "Установленные модули и доступные действия. Звезда закрепляет возможность на экране «Сейчас».",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { onQueryChange(it.take(120)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Поиск по модулям и действиям") },
                shape = RoundedCornerShape(16.dp),
            )

            if (coreMatches.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                Text("Быстрый доступ", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(
                    "Журнал, виджеты, настройки и функции телефона",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                coreMatches.chunked(2).forEach { row ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        row.forEach { core ->
                            CoreTile(
                                core = core,
                                pinned = core.pinId in pins,
                                canPin = userId != null,
                                onClick = { onOpenRoute(coreRoute(core)) },
                                onTogglePin = { onTogglePin(core.pinId) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Установленные модули",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (catalogLoaded && query.isBlank() && userId != null) {
                    Text(
                        catalog.size.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))

            if (!catalogLoaded || loadingCatalog) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            }

            when {
                userId == null -> EmptyCapabilityCard(
                    "Войдите в учётную запись, чтобы увидеть личные модули, действия и закрепления.",
                )
                catalogLoaded && catalog.isEmpty() -> EmptyCapabilityCard(
                    "Нет установленных и включённых модулей. Откройте каталог, чтобы добавить возможности.",
                )
                catalogLoaded && query.isNotBlank() &&
                    search.modules.isEmpty() && search.actions.isEmpty() -> EmptyCapabilityCard(
                    "Ничего не найдено. Измените запрос или откройте каталог модулей.",
                )
                catalogLoaded -> {
                    if (query.isNotBlank() && search.modules.isNotEmpty()) {
                        Text(
                            "Найдено модулей: ${search.modules.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    search.modules.forEach { module ->
                        val matchedAction = if (query.isNotBlank()) {
                            search.actions.firstOrNull { it.module.moduleId == module.moduleId }?.action
                        } else {
                            null
                        }
                        ModuleCard(
                            module = module,
                            matchedAction = matchedAction,
                            pinned = CapabilityPins.modulePinId(module.moduleId) in pins,
                            canPin = userId != null,
                            onTogglePin = { onTogglePin(CapabilityPins.modulePinId(module.moduleId)) },
                            onOpenModule = { panelId ->
                                onOpenRoute(moduleRoute(module, panelId, matchedAction))
                            },
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (search.actions.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text("Действия", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        search.actions.forEach { match ->
                            ActionSearchRow(
                                match = match,
                                onClick = {
                                    onOpenRoute(moduleRoute(match.module, focusAction = match.action))
                                },
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            Text("Установка и настройка модулей", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onOpenRoute(QuickRoute.Settings("catalog")) },
                    modifier = Modifier.weight(1f),
                ) { Text("Каталог модулей", maxLines = 2) }
                OutlinedButton(
                    onClick = { onOpenRoute(QuickRoute.Settings("integrations")) },
                    modifier = Modifier.weight(1f),
                ) { Text("Управление модулями", maxLines = 2) }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun EmptyCapabilityCard(text: String) {
    Card(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        ),
    ) {
        Text(
            text,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CoreTile(
    core: CoreCapability,
    pinned: Boolean,
    canPin: Boolean,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier
            .heightIn(min = 112.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    coreIcon(core),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.weight(1f))
                if (canPin) {
                    PinIconButton(pinned = pinned, onToggle = onTogglePin)
                } else {
                    Spacer(Modifier.width(8.dp))
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                core.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                core.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ModuleMonogram(name: String, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(40.dp)
            .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.trim().take(1).uppercase().ifBlank { "•" },
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
        )
    }
}

@Composable
private fun ModuleCard(
    module: CapabilityModule,
    matchedAction: CapabilityAction?,
    pinned: Boolean,
    canPin: Boolean,
    onTogglePin: () -> Unit,
    onOpenModule: (String?) -> Unit,
) {
    Card(
        Modifier
            .fillMaxWidth()
            .clickable { onOpenModule(null) },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ModuleMonogram(module.name)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        module.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildString {
                        if (module.actions.isNotEmpty()) append(actionsCountLabel(module.actions.size))
                        if (module.hasPanel) {
                            if (isNotEmpty()) append(" · ")
                            append("есть панель")
                        }
                    }
                    if (meta.isNotBlank()) {
                        Text(
                            meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (canPin) PinIconButton(pinned = pinned, onToggle = onTogglePin)
            }
            if (module.description.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    module.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (matchedAction != null && !module.hasPanel) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Найдено действие: ${matchedAction.title}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (module.panels.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                module.panels.forEach { panel ->
                    OutlinedButton(
                        onClick = { onOpenModule(panel.panelId) },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            "Открыть панель: ${panel.title}",
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                }
            } else {
                if (module.actions.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Доступные действия: " +
                            module.actions.take(4).joinToString(" · ") { it.title } +
                            if (module.actions.size > 4) "…" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Открыть описание и начать диалог",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ActionSearchRow(
    match: CapabilityActionMatch,
    onClick: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    match.action.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    match.module.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (match.action.description.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        match.action.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                Icons.Default.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// --------------------------------------------------------------- module info

@Composable
private fun ModuleInfoRoute(
    runtime: AssistantRuntime,
    userId: String?,
    module: CapabilityModule?,
    catalogLoaded: Boolean,
    focusTool: String?,
    pinned: Boolean,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onOpenChat: (String) -> Unit,
    onOpenRoute: (QuickRoute) -> Unit,
) {
    if (!catalogLoaded) {
        Column(Modifier.fillMaxSize()) {
            QuickTopBar(module?.name ?: "Модуль", onBack = onBack)
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
        }
        return
    }

    val available = module != null && userId != null &&
        runtime.toolRuntime.isInstalledFor(userId, module.moduleId) &&
        runtime.toolRuntime.isModuleEnabled(userId, module.moduleId)

    if (module == null || !available) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            QuickTopBar(module?.name ?: "Модуль", onBack = onBack)
            Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Модуль отключён, удалён или больше не доступен для вашей учётной записи.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onBack) { Text("К возможностям") }
            }
        }
        return
    }

    var draft by remember(module.moduleId) { mutableStateOf("") }
    LaunchedEffect(module.moduleId, focusTool) {
        val action = focusTool?.let { tool -> module.actions.firstOrNull { it.toolName == tool } }
        draft = if (action != null) CapabilityCatalog.topicDraftForAction(action.title) else ""
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        QuickTopBar(
            title = module.name,
            onBack = onBack,
            actions = {
                if (userId != null) PinIconButton(pinned = pinned, onToggle = onTogglePin)
            },
        )
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ModuleMonogram(module.name, Modifier.size(48.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        module.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    val meta = listOf(
                        module.version.takeIf { it.isNotBlank() }?.let { "v$it" },
                        if (module.actions.isNotEmpty()) actionsCountLabel(module.actions.size) else null,
                    ).filterNotNull().joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(
                            meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                module.description.ifBlank { "Описание модуля не указано." },
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                lineHeight = 22.sp,
            )

            Spacer(Modifier.height(18.dp))
            Text("Доступные действия", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "Выберите тему: её можно подставить в поле ниже или сразу открыть чат с готовым текстом. Ничего не отправляется автоматически.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            if (module.actions.isEmpty()) {
                EmptyCapabilityCard(
                    "Для вашей учётной записи нет доступных действий. Проверьте настройки модуля или его подключение.",
                )
                Spacer(Modifier.height(8.dp))
            } else {
                module.actions.forEach { action ->
                    ActionInfoCard(
                        action = action,
                        focused = focusTool != null && action.toolName == focusTool,
                        onInsert = { draft = CapabilityCatalog.topicDraftForAction(action.title).take(2_000) },
                        onStart = {
                            val text = CapabilityCatalog.topicDraftForAction(action.title)
                            if (text.isNotBlank()) onOpenChat(text)
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }

            Spacer(Modifier.height(12.dp))
            Text("Начать диалог", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "Поле можно отредактировать. В чате сообщение тоже останется в поле ввода и отправится только после нажатия «Отправить».",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it.take(2_000) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Сообщение для чата") },
                placeholder = { Text("Напишите, о чём спросить Афину") },
                minLines = 2,
                maxLines = 5,
            )

            Spacer(Modifier.height(10.dp))
            if (module.examples.isNotEmpty()) {
                Text("Готовые примеры", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Нажмите на пример, чтобы подставить его в поле выше.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    module.examples.forEach { example ->
                        AssistChip(
                            onClick = { draft = example.take(2_000) },
                            label = { Text(example, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            OutlinedButton(
                onClick = {
                    val text = CapabilityCatalog.topicDraftForModule(module.name)
                    if (text.isNotBlank()) draft = text
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Обсудить «${module.name}»", maxLines = 2, overflow = TextOverflow.Ellipsis)
            }

            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { onOpenChat(draft.trim()) },
                enabled = draft.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Открыть чат с этим текстом")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Откроется обычный чат: сообщение не уйдёт, пока вы не нажмёте «Отправить».",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(16.dp))
            OutlinedButton(
                onClick = { onOpenRoute(QuickRoute.Settings("integrations")) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Настройки модуля")
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun ActionInfoCard(
    action: CapabilityAction,
    focused: Boolean,
    onInsert: () -> Unit,
    onStart: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            1.dp,
            if (focused) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
        ),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 4.dp)) {
            Text(
                action.title,
                style = MaterialTheme.typography.titleMedium,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (action.description.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    action.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onInsert) { Text("В поле") }
                TextButton(onClick = onStart) { Text("Начать диалог") }
            }
        }
    }
}

// ------------------------------------------------------------- sub-pages

@Composable
private fun JournalRoute(
    api: LocalApi,
    message: (String) -> Unit,
    onBack: () -> Unit,
) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        QuickTopBar("Журнал", onBack = onBack)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            JournalScreen(
                api = api,
                message = message,
                selectedId = selectedId,
                onSelect = { selectedId = it },
            )
        }
    }
}

@Composable
private fun SettingsRoute(
    runtime: AssistantRuntime,
    api: LocalApi,
    route: QuickRoute.Settings,
    onBack: () -> Unit,
    onLogout: (() -> Unit)?,
    onRequestMic: () -> Unit,
    message: (String) -> Unit,
    onOpenRoute: (QuickRoute) -> Unit,
) {
    if (route.page == null) {
        Column(Modifier.fillMaxSize()) {
            QuickTopBar("Настройки", onBack = onBack)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                SettingsScreen(runtime, api) { page -> onOpenRoute(QuickRoute.Settings(page)) }
            }
        }
    } else {
        SettingsDetailScreen(
            page = route.page,
            runtime = runtime,
            api = api,
            onBack = onBack,
            onLogout = onLogout ?: { message("Выход доступен в основном приложении.") },
            onRequestMic = onRequestMic,
            message = message,
            onNavigate = { next -> onOpenRoute(QuickRoute.Settings(next)) },
        )
    }
}
