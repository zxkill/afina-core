@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.afina.core.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import dev.afina.core.dashboard.CapabilityPins
import dev.afina.core.dashboard.CapabilityService
import dev.afina.core.dashboard.CoreCapability
import dev.afina.core.dashboard.QuickAccessPolicy
import dev.afina.core.dashboard.ResolvedPin
import dev.afina.core.i18n.AppLanguage
import androidx.compose.ui.unit.sp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.ApiCallException
import dev.afina.core.app.LocalApi
import dev.afina.core.model.IntegrationDto
import dev.afina.core.model.ServerStage
import dev.afina.core.model.ServerState
import dev.afina.core.observability.RequestTrace

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

// OLED palette: true black, no full-screen gradients, no pure white, no bright fills.
private val TextPrimary = Color(0xFFB0BDB4)
private val TextMuted = Color(0xFF8FA69B)
private val ClockColor = Color(0xFFADBAB2)
private val Mint = Color(0xFF4FBF8C)
private val Amber = Color(0xFFC9A45E)
private val Blue = Color(0xFF6E96D8)
private val Coral = Color(0xFFD97A6E)
private val Hairline = Color(0xFF141414)
private val SurfaceBlack = Color.Black

private data class DashSnapshot(
    val serverRunning: Boolean = false,
    val version: String = "",
    val address: String = "",
    val uptimeS: Long = 0,
    val speechReady: Boolean = false,
    val ttsLoaded: Boolean = false,
    val ttsEngine: String = "",
    val ttsVoice: String = "",
    val llmModel: String = "",
    val llmProvider: String = "",
    val llmState: String = "unknown",
    val llmFallbackActive: Boolean = false,
    val llmAutoSelect: Boolean = false,
    val requestP50: Double = 0.0,
    val requestP95: Double = 0.0,
    val asrP50: Double = 0.0,
    val asrP95: Double = 0.0,
    val firstDeltaP50: Double = 0.0,
    val firstDeltaP95: Double = 0.0,
    val firstAudioP50: Double = 0.0,
    val firstAudioP95: Double = 0.0,
    val toolSelectP50: Double = 0.0,
    val toolSelectP95: Double = 0.0,
    val devices: Int = 0,
    val queueDepth: Int = 0,
    val cpuset: String = "",
    val cores: Int = 0,
    val traces: List<RequestTrace> = emptyList(),
)

private data class BatteryState(val percent: Int, val charging: Boolean)

private enum class ScenePage(val title: String) {
    NOW("Сейчас"),
    WIDGETS("Виджеты"),
    ACTIVITY("Активность"),
}

// ------------------------------------------------------------------ entry

@Composable
fun DashboardScreen(
    runtime: AssistantRuntime,
    oled: OledController,
    onOpenPanel: (String?, String?) -> Unit,
    onRequestMic: () -> Unit = {},
    onLoginRequested: () -> Unit = {},
    onLogoutRequested: () -> Unit = {},
) {
    val context = LocalContext.current
    val settings = runtime.settings
    var dash by remember { mutableStateOf(DashSnapshot()) }
    var battery by remember { mutableStateOf(BatteryState(0, false)) }
    var shadeOpen by remember { mutableStateOf(false) }
    var quickRoute by remember { mutableStateOf<QuickRoute?>(null) }
    var pinnedCapabilities by remember { mutableStateOf<List<ResolvedPin>>(emptyList()) }
    var nowPageVisible by remember { mutableStateOf(true) }
    val wakeRequest by runtime.displayWakeRequest.collectAsState()
    val serverState by runtime.serverState.collectAsState()
    val accessLocked by runtime.accessLocked.collectAsState()
    val wake by runtime.wakeState.collectAsState()
    val api = remember { LocalApi(runtime) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var confirmationBusy by remember(serverState.confirmationId) { mutableStateOf(false) }
    val locked = serverState.locked || accessLocked || runtime.isEffectivelyLocked()

    fun message(text: String) {
        scope.launch { snackbar.showSnackbar(text) }
    }

    LaunchedEffect(serverState.stage) {
        oled.updateListening(
            serverState.stage == ServerStage.LISTENING || serverState.stage == ServerStage.WAKE,
        )
    }
    LaunchedEffect(serverState.stage, serverState.since) {
        if (serverState.stage != ServerStage.IDLE) oled.touch()
    }
    LaunchedEffect(wake.listening, wakeRequest) {
        if (wake.listening || wakeRequest > 0) oled.touch()
    }

    LaunchedEffect(oled.mode, serverState.locked) {
        if (oled.mode != OledMode.ACTIVE || serverState.locked) quickRoute = null
    }

    // Pins and module metadata are local (no network). The refresh loop only
    // runs on the visible, active "Сейчас" page: never at night, while locked,
    // while the capability hub is open, or when another pager page is shown.
    // Core-only pins skip catalog construction entirely.
    val pinsRefreshActive = oled.mode == OledMode.ACTIVE &&
        !locked &&
        quickRoute == null &&
        nowPageVisible
    LaunchedEffect(pinsRefreshActive, accessLocked) {
        if (!pinsRefreshActive) return@LaunchedEffect
        while (true) {
            val sessionUserId = runtime.currentUser()?.userId
            val localOwnerUserId = if (sessionUserId == null) {
                runtime.localOwnerPrincipal()?.userId
            } else {
                null
            }
            val ownerId = QuickAccessPolicy.userId(
                sessionUserId = sessionUserId,
                localOwnerUserId = localOwnerUserId,
                allowLocalOwnerContext = true,
                locked = locked,
            )
            pinnedCapabilities = if (ownerId == null) {
                emptyList()
            } else {
                withContext(Dispatchers.IO) {
                    val ids = runtime.dashboard.pinnedCapabilities(ownerId)
                    if (ids.isEmpty()) {
                        emptyList()
                    } else {
                        val modules = if (CapabilityPins.hasModulePins(ids)) {
                            CapabilityService(runtime).modules(ownerId)
                        } else {
                            emptyList()
                        }
                        CapabilityPins.resolve(ids, modules)
                    }
                }
            }
            delay(4_000)
        }
    }
    LaunchedEffect(locked) {
        if (locked) {
            pinnedCapabilities = emptyList()
        }
    }

    LaunchedEffect(oled.mode) {
        while (true) {
            dash = withContext(Dispatchers.IO) { loadDash(runtime) }
            battery = readBattery(context)
            val wait = when (oled.mode) {
                OledMode.ACTIVE -> settings.getInt("poll_active_ms")
                OledMode.IDLE -> settings.getInt("poll_idle_ms")
                OledMode.NIGHT -> settings.getInt("poll_night_ms")
                OledMode.OFF -> settings.getInt("poll_night_ms")
            }
            delay(wait.toLong())
        }
    }
    // Smooth the periodic anti-burn-in offset (small transform, 220 ms).
    // Continuous random jumps were removed from OledController; this makes the
    // remaining 60 s shift a short glide instead of a visible snap.
    val shiftX by animateFloatAsState(oled.shiftX.toFloat(), tween(220))
    val shiftY by animateFloatAsState(oled.shiftY.toFloat(), tween(220))

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                        oled.touch()
                    }
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = shiftX
                    translationY = shiftY
                    alpha = oled.contentAlpha
                },
        ) {
            when (oled.mode) {
                OledMode.ACTIVE -> {
                    val activeQuick = quickRoute
                    if (activeQuick != null) {
                        QuickAccessHost(
                            runtime = runtime,
                            api = api,
                            initialRoute = activeQuick,
                            onExit = { quickRoute = null },
                            onRequestMic = onRequestMic,
                            message = ::message,
                            onLogout = onLogoutRequested,
                            onLogin = onLoginRequested,
                            useLocalOwnerContext = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        ActiveScene(
                            runtime = runtime,
                            settings = settings,
                            oled = oled,
                            dash = dash,
                            state = serverState,
                            battery = battery,
                            pinned = pinnedCapabilities,
                            onOpenPanel = onOpenPanel,
                            onOpenQuick = { route -> quickRoute = route },
                            onOpenPinsEditor = { quickRoute = QuickRoute.All },
                            onOpenJournal = { quickRoute = QuickRoute.Journal },
                            onNowVisibleChanged = { nowPageVisible = it },
                            onLock = { runtime.setAccessLocked(true, "dashboard") },
                        )
                    }
                }
                OledMode.IDLE -> IdleScene(settings, oled, serverState)
                OledMode.NIGHT -> NightScene(settings, oled, serverState)
                OledMode.OFF -> Unit
            }
        }
        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
        )
        // Top edge pull-down shade. It only occupies 32 dp and never blocks
        // the scene's central touch target.
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(32.dp)
                .pointerInput(Unit) {
                    var total = 0f
                    detectVerticalDragGestures(
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            total += dragAmount
                        },
                        onDragEnd = { if (total > 28f) shadeOpen = true },
                    )
                },
        )
        AnimatedVisibility(
            visible = shadeOpen,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            ShadeOverlay(
                settings = settings,
                oled = oled,
                onClose = { shadeOpen = false },
                onOpenPanel = {
                    shadeOpen = false
                    onOpenPanel(null, null)
                },
            )
        }
        if (serverState.locked || locked) {
            AccessLockOverlay(runtime)
        } else if (oled.mode != OledMode.ACTIVE) {
            IconButton(
                onClick = { runtime.setAccessLocked(true, "dashboard") },
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 40.dp, end = 16.dp),
            ) {
                Icon(Icons.Default.Lock, contentDescription = "Заблокировать Афину", tint = TextMuted)
            }
        }
    }
    if (!serverState.locked && serverState.confirmationId.isBlank() && serverState.displayText.isNotBlank()) {
        val detail = serverState.displayText
        val close = { runtime.updateServerState(reply = serverState.lastReply); Unit }
        AlertDialog(
            onDismissRequest = close,
            title = { Text("Результат") },
            text = {
                Text(detail, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
        )
    }
    if (serverState.confirmationId.isNotBlank() && !serverState.locked) {
        val confirmationId = serverState.confirmationId
        fun settle(approve: Boolean) {
            if (confirmationBusy) return
            confirmationBusy = true
            scope.launch {
                try {
                    val result = api.confirm(confirmationId, approve)
                    runtime.updateServerState(
                        stage = ServerStage.IDLE,
                        reply = result.text.orEmpty().ifBlank { if (approve) "Готово." else "Действие отменено." },
                        displayText = result.displayText.orEmpty(),
                        clearConfirmation = true,
                        broadcast = true,
                    )
                } catch (e: Throwable) {
                    val message = when {
                        e is ApiCallException && e.code == "confirmation_expired" ->
                            "Подтверждение истекло. Скажите «почисти почту» ещё раз."
                        e is ApiCallException && e.code == "confirmation_owner_mismatch" ->
                            "Это подтверждение больше не принадлежит вам."
                        approve -> "Не удалось подтвердить действие: ${e.message ?: "неизвестная ошибка"}"
                        else -> "Действие отменено."
                    }
                    runtime.updateServerState(
                        stage = if (approve) ServerStage.ERROR else ServerStage.IDLE,
                        reply = message,
                        clearConfirmation = true,
                        broadcast = true,
                    )
                } finally {
                    confirmationBusy = false
                }
            }
        }
        AlertDialog(
            onDismissRequest = { settle(false) },
            title = { Text("Подтвердите действие") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(serverState.confirmationPrompt.ifBlank { serverState.lastReply })
                }
            },
            confirmButton = {
                TextButton(onClick = { settle(true) }, enabled = !confirmationBusy) { Text("Подтвердить") }
            },
            dismissButton = {
                TextButton(onClick = { settle(false) }, enabled = !confirmationBusy) { Text("Отмена") }
            },
        )
    }
}

// ------------------------------------------------------------------ scene

@Composable
private fun ActiveScene(
    runtime: AssistantRuntime,
    settings: SettingsRegistryView,
    oled: OledController,
    dash: DashSnapshot,
    state: ServerState,
    battery: BatteryState,
    pinned: List<ResolvedPin>,
    onOpenPanel: (String?, String?) -> Unit,
    onOpenQuick: (QuickRoute) -> Unit,
    onOpenPinsEditor: () -> Unit,
    onOpenJournal: () -> Unit,
    onNowVisibleChanged: (Boolean) -> Unit,
    onLock: () -> Unit,
) {
    if (state.locked) {
        // Safe lock scene: no reply, phrases, pins, widgets or activity.
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ClockBlock(
                OledMode.ACTIVE,
                82.sp,
                showDate = true,
                seconds = settings.getBool("clock_seconds"),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Lock, contentDescription = null, tint = Amber, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    "АФИНА ЗАБЛОКИРОВАНА",
                    color = Amber,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 1.5.sp,
                )
            }
            Text("Разблокируйте на дашборде, чтобы продолжить.", color = TextMuted, fontSize = 12.sp)
        }
        return
    }
    val pager = rememberPagerState(pageCount = { ScenePage.entries.size })
    LaunchedEffect(pager.currentPage) {
        onNowVisibleChanged(pager.currentPage == ScenePage.NOW.ordinal)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        Column(Modifier.fillMaxSize()) {
            SceneHeader(dash, battery, onOpenPanel, onLock)
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f),
                pageSpacing = 12.dp,
            ) { page ->
                when (ScenePage.entries[page]) {
                    ScenePage.NOW -> NowPage(
                        runtime = runtime,
                        settings = settings,
                        wide = wide,
                        dash = dash,
                        state = state,
                        battery = battery,
                        pinned = pinned,
                        onOpenQuick = onOpenQuick,
                        onOpenPinsEditor = onOpenPinsEditor,
                        onOpenJournal = onOpenJournal,
                    )
                    ScenePage.WIDGETS -> WidgetsPage(runtime = runtime, onOpenPanel = onOpenPanel)
                    ScenePage.ACTIVITY -> ActivityPage(dash, state, onOpenJournal)
                }
            }
            PageDots(
                selected = pager.currentPage,
                titles = ScenePage.entries.map { it.title },
            )
        }
    }
}

@Composable
private fun NowPage(
    runtime: AssistantRuntime,
    settings: SettingsRegistryView,
    wide: Boolean,
    dash: DashSnapshot,
    state: ServerState,
    battery: BatteryState,
    pinned: List<ResolvedPin>,
    onOpenQuick: (QuickRoute) -> Unit,
    onOpenPinsEditor: () -> Unit,
    onOpenJournal: () -> Unit,
) {
    val listening = state.stage == ServerStage.LISTENING || state.stage == ServerStage.WAKE
    val busy = state.stage in setOf(
        ServerStage.THINKING,
        ServerStage.TOOL,
        ServerStage.SPEAKING,
        ServerStage.CONFIRM,
    )
    val startListening = {
        if (!runtime.isEffectivelyLocked() && !state.locked && !listening && !busy) {
            if (!runtime.requestManualListen()) {
                runtime.updateServerState(
                    stage = ServerStage.ERROR,
                    error = if (runtime.settings.getBool("wake_mute")) "wake_muted" else "wake_disabled",
                )
            }
        }
    }
    if (wide) {
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(
                Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Spacer(Modifier.height(8.dp))
                NowConversation(
                    runtime = runtime,
                    settings = settings,
                    state = state,
                    battery = battery,
                    wide = true,
                    onOpenJournal = onOpenJournal,
                )
            }
            Column(
                Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Spacer(Modifier.height(8.dp))
                SectionLabel("БЫСТРЫЕ ДЕЙСТВИЯ")
                NowActionGrid(
                    speakEnabled = !listening && !busy,
                    speakHint = if (listening) "Слушаю…" else null,
                    onSpeak = startListening,
                    onOpenChat = { onOpenQuick(QuickRoute.Chat()) },
                    onOpenPresence = { onOpenQuick(QuickRoute.Presence) },
                    onOpenCapabilities = { onOpenQuick(QuickRoute.All) },
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionLabel("ЗАКРЕПЛЕНО", Modifier.weight(1f))
                    if (pinned.isNotEmpty()) {
                        TextButton(onClick = onOpenPinsEditor) {
                            Text("Настроить", color = TextMuted, fontSize = 11.sp)
                        }
                    }
                }
                if (pinned.isEmpty()) {
                    Text(
                        "Закрепите нужные модули и разделы в «Все возможности».",
                        color = TextMuted,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                } else {
                    PinnedGrid(pinned, onOpenQuick)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    } else {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NowConversation(
                runtime = runtime,
                settings = settings,
                state = state,
                battery = battery,
                wide = false,
                onOpenJournal = onOpenJournal,
            )
            NowActionGrid(
                speakEnabled = !listening && !busy,
                speakHint = if (listening) "Слушаю…" else null,
                onSpeak = startListening,
                onOpenChat = { onOpenQuick(QuickRoute.Chat()) },
                onOpenPresence = { onOpenQuick(QuickRoute.Presence) },
                onOpenCapabilities = { onOpenQuick(QuickRoute.All) },
            )
            if (pinned.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionLabel("ЗАКРЕПЛЕНО", Modifier.weight(1f))
                    TextButton(onClick = onOpenPinsEditor) {
                        Text("Изменить", color = TextMuted, fontSize = 11.sp)
                    }
                }
                PinnedGrid(pinned, onOpenQuick)
            }
        }
    }
}

@Composable
private fun NowConversation(
    runtime: AssistantRuntime,
    settings: SettingsRegistryView,
    state: ServerState,
    battery: BatteryState,
    wide: Boolean,
    onOpenJournal: () -> Unit,
) {
    ClockBlock(
        OledMode.ACTIVE,
        if (wide) 82.sp else 68.sp,
        showDate = true,
        seconds = settings.getBool("clock_seconds"),
    )
    StageLine(state, onStop = { runtime.stopAnswer() })
    DialogueCard(state, onOpenJournal)
    Text(
        "Нажмите «Говорить», чтобы начать разговор",
        color = TextMuted,
        fontSize = 11.sp,
    )
    Text(
        if (battery.charging) "${AppLanguage.t("НА ЗАРЯДКЕ", "CHARGING")} ${battery.percent}%"
        else "${AppLanguage.t("БАТАРЕЯ", "BATTERY")} ${battery.percent}%",
        color = TextMuted,
        fontSize = 10.sp,
        letterSpacing = 1.sp,
    )
}

@Composable
private fun NowActionGrid(
    speakEnabled: Boolean,
    speakHint: String?,
    onSpeak: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenPresence: () -> Unit,
    onOpenCapabilities: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        NowActionTile(
            label = "Говорить",
            icon = Icons.Default.PlayArrow,
            accent = Mint,
            onClick = onSpeak,
            enabled = speakEnabled,
            hint = speakHint,
            modifier = Modifier.weight(1f),
        )
        NowActionTile(
            label = "Чат",
            icon = Icons.Default.Send,
            accent = Blue,
            onClick = onOpenChat,
            modifier = Modifier.weight(1f),
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        NowActionTile(
            label = "Афина",
            icon = Icons.Default.Face,
            accent = Amber,
            onClick = onOpenPresence,
            modifier = Modifier.weight(1f),
        )
        NowActionTile(
            label = "Все возможности",
            icon = Icons.Default.Build,
            accent = Mint,
            onClick = onOpenCapabilities,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun NowActionTile(
    label: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    hint: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier
            .heightIn(min = 68.dp)
            .background(SurfaceBlack, RoundedCornerShape(16.dp))
            .border(
                1.dp,
                if (enabled) Color(0xFF1D1D1D) else Color(0xFF131313),
                RoundedCornerShape(16.dp),
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) accent else TextMuted.copy(alpha = 0.5f),
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label,
                color = if (enabled) TextPrimary else TextMuted,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 18.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!hint.isNullOrBlank()) {
                Text(
                    hint,
                    color = TextMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PinnedGrid(
    pinned: List<ResolvedPin>,
    onOpenQuick: (QuickRoute) -> Unit,
) {
    pinned.chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            row.forEach { pin ->
                val route = quickRouteForPinned(pin)
                if (route != null) {
                    PinnedCapabilityTile(
                        pin = pin,
                        modifier = Modifier.weight(1f),
                        onClick = { onOpenQuick(route) },
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
            }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun PinnedCapabilityTile(
    pin: ResolvedPin,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier
            .heightIn(min = 58.dp)
            .background(SurfaceBlack, RoundedCornerShape(14.dp))
            .border(1.dp, Color(0xFF1D1D1D), RoundedCornerShape(14.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = when (pin.core) {
            CoreCapability.JOURNAL -> Icons.Default.List
            CoreCapability.WIDGETS -> Icons.Default.Home
            CoreCapability.SETTINGS -> Icons.Default.Settings
            CoreCapability.PHONE -> Icons.Default.Phone
            null -> Icons.Default.Star
        }
        Icon(
            icon,
            contentDescription = null,
            tint = if (pin.core != null) Mint else Amber,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                pin.title,
                color = TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 17.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (pin.subtitle.isNotBlank()) {
                Text(
                    pin.subtitle,
                    color = TextMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun quickRouteForPinned(pin: ResolvedPin): QuickRoute? {
    pin.core?.let { core ->
        return when (core) {
            CoreCapability.JOURNAL -> QuickRoute.Journal
            CoreCapability.WIDGETS -> QuickRoute.Widgets
            CoreCapability.SETTINGS -> QuickRoute.Settings()
            CoreCapability.PHONE -> QuickRoute.Phone
        }
    }
    val module = pin.module ?: return null
    return if (module.panels.isNotEmpty()) {
        QuickRoute.ModulePanels(module.moduleId, module.panels.firstOrNull()?.panelId)
    } else {
        QuickRoute.ModuleInfo(module.moduleId)
    }
}

// ------------------------------------------------------------------ activity

@Composable
private fun ActivityPage(
    dash: DashSnapshot,
    state: ServerState,
    onOpenJournal: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Text("АКТИВНОСТЬ", color = TextMuted, fontSize = 11.sp, letterSpacing = 2.sp)
        Text(
            "${dash.version.ifBlank { "AFINA CORE" }} · ${formatUptime(dash.uptimeS)}",
            color = TextPrimary,
            fontSize = 14.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCard("УСТРОЙСТВА", "${dash.devices}", "сопряжено", Blue, Modifier.weight(1f))
            MetricCard("ОЧЕРЕДЬ", "${dash.queueDepth}", "задач", Amber, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCard("МОДЕЛЬ", llmLabel(dash.llmState, dash.llmFallbackActive, dash.llmAutoSelect), listOf(dash.llmProvider, dash.llmModel).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "не настроена" }, llmColor(dash.llmState, dash.llmFallbackActive), Modifier.weight(1f))
            MetricCard("ГОЛОС", if (dash.ttsLoaded) "ГОТОВ" else "ЗАГРУЗКА", dash.ttsVoice.ifBlank { "—" }, if (dash.ttsLoaded) Mint else Amber, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCard("ОТВЕТ", latencyPair(dash.requestP50, dash.requestP95), "p50 / p95", Blue, Modifier.weight(1f))
            MetricCard("РАСПОЗНАВАНИЕ", latencyPair(dash.asrP50, dash.asrP95), "p50 / p95", Mint, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCard("ПЕРВЫЙ ТЕКСТ", latencyPair(dash.firstDeltaP50, dash.firstDeltaP95), "p50 / p95", Amber, Modifier.weight(1f))
            MetricCard("ИНСТРУМЕНТЫ", latencyPair(dash.toolSelectP50, dash.toolSelectP95), "p50 / p95", Blue, Modifier.weight(1f))
        }
        MetricCard("ПЕРВЫЙ ЗВУК", latencyPair(dash.firstAudioP50, dash.firstAudioP95), "p50 / p95 · голосовая активация", Mint, Modifier.fillMaxWidth())
        MetricCard("ПРОЦЕССОР", dash.cpuset.ifBlank { "—" }, "${dash.cores} ядер", Amber, Modifier.fillMaxWidth())
        ActivityList(dash.traces, onOpenJournal)
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ActivityList(traces: List<RequestTrace>, onOpenJournal: () -> Unit) {
    HairlineCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("ПОСЛЕДНИЕ КОМАНДЫ", Modifier.weight(1f))
            TextButton(onClick = onOpenJournal) { Text("Журнал") }
        }
        if (traces.isEmpty()) {
            Text("Команд пока нет. Скажите «Афина…».", color = TextMuted, fontSize = 12.sp)
        }
        traces.take(8).forEach { trace ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(6.dp).background(traceColor(trace.status), RoundedCornerShape(50)))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(traceLabel(trace.route, trace.model), color = TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${formatTraceTime(trace.createdAt)} · ${statusLabel(trace.status)} · ${formatLatency(trace.totalMs)}" +
                            trace.provider.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                        color = TextMuted,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------ widgets

@Composable
private fun WidgetsPage(
    runtime: AssistantRuntime,
    onOpenPanel: (String?, String?) -> Unit,
) {
    val userId = runtime.currentUser()?.userId ?: runtime.adminUser()?.userId
    if (userId.isNullOrBlank()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Сначала создайте владельца", color = TextMuted, fontSize = 13.sp)
        }
    } else {
        DashboardWidgets(
            runtime = runtime,
            userId = userId,
            onOpenPage = { page -> onOpenPanel(page, null) },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

// ------------------------------------------------------------------ cards

@Composable
private fun DialogueCard(state: ServerState, onOpenJournal: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    HairlineCard(Modifier.fillMaxWidth()) {
        SectionLabel("ВЫ СКАЗАЛИ")
        Text(
            if (state.locked) "Команды отключены"
            else state.lastPhrase.ifBlank { "Скажите «Афина…» или нажмите «Говорить»." },
            color = TextMuted,
            fontSize = 17.sp,
            lineHeight = 22.sp,
            maxLines = if (expanded) 12 else 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable { if (!state.locked) expanded = !expanded },
        )
        Spacer(Modifier.height(6.dp))
        SectionLabel("ОТВЕТ")
        Text(
            if (state.locked) "Разблокируйте на дашборде, чтобы продолжить."
            else state.lastReply.ifBlank { "Готова помочь." },
            color = TextMuted,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            maxLines = if (expanded) 16 else 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable { if (!state.locked) expanded = !expanded },
        )
        if (state.stage == ServerStage.ERROR && !state.locked) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(errorText(state.errorCode), color = Coral, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onOpenJournal) { Text("Подробнее") }
            }
        }
    }
}

@Composable
private fun StageLine(
    state: ServerState,
    onStop: () -> Unit,
    onStartListen: (() -> Unit)? = null,
) {
    val color = if (state.locked) Amber else stageColor(state.stage)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (state.locked) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = Amber, modifier = Modifier.size(14.dp))
        } else when (state.stage) {
            ServerStage.THINKING -> PulseDot(color)
            ServerStage.WAKE, ServerStage.LISTENING -> LevelBar(state.micLevel, color, 74.dp)
            ServerStage.SPEAKING -> LevelBar(state.ttsLevel, color, 74.dp)
            else -> Box(Modifier.size(7.dp).background(color, RoundedCornerShape(50)))
        }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (state.locked) "ЗАБЛОКИРОВАНО" else stageHeadline(state),
                color = color,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 1.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.stage == ServerStage.ERROR && state.errorCode.isNotBlank()) {
                Text(errorText(state.errorCode), color = Coral, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (state.stage == ServerStage.SPEAKING) {
            TextButton(onClick = onStop) { Text("Стоп", color = Mint) }
        } else if (state.stage == ServerStage.LISTENING && onStartListen == null) {
            // no-op: listening is already active
        }
    }
}

@Composable
private fun PulseDot(color: Color) {
    val transition = rememberInfiniteTransition()
    val alpha by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(tween(1_500), RepeatMode.Reverse),
    )
    Box(Modifier.size(8.dp).background(color.copy(alpha = alpha), RoundedCornerShape(50)))
}

@Composable
private fun LevelBar(level: Float, color: Color, width: androidx.compose.ui.unit.Dp) {
    Box(
        Modifier.width(width).height(6.dp).border(1.dp, Hairline, RoundedCornerShape(3.dp)),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .width(width * level.coerceIn(0f, 1f))
                .background(color.copy(alpha = 0.85f), RoundedCornerShape(3.dp)),
        )
    }
}

// ------------------------------------------------------------------ idle/night

@Composable
private fun IdleScene(settings: SettingsRegistryView, oled: OledController, state: ServerState) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val alignment = when (oled.anchorIndex) {
            0 -> Alignment.TopStart
            2 -> Alignment.TopEnd
            else -> Alignment.Center
        }
        Column(
            Modifier
                .align(alignment)
                .padding(horizontal = 32.dp, vertical = if (alignment == Alignment.Center) 0.dp else 28.dp),
            horizontalAlignment = if (alignment == Alignment.Center) Alignment.CenterHorizontally else Alignment.Start,
        ) {
            ClockBlock(OledMode.IDLE, if (wide) 76.sp else 56.sp, showDate = false, seconds = false)
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(6.dp).background(stageColor(state.stage), RoundedCornerShape(50)))
                Text(
                    stageLabel(state.stage).uppercase(Locale.ROOT),
                    color = stageColor(state.stage),
                    fontSize = 11.sp,
                    letterSpacing = 2.sp,
                )
            }
        }
    }
}

@Composable
private fun NightScene(settings: SettingsRegistryView, oled: OledController, state: ServerState) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            if (settings.getBool("night_show_clock")) {
                ClockBlock(OledMode.NIGHT, if (wide) 64.sp else 48.sp, showDate = false, seconds = false)
            }
            Spacer(Modifier.height(10.dp))
            Box(Modifier.size(4.dp).background(stageColor(state.stage), RoundedCornerShape(50)))
        }
    }
}

// ------------------------------------------------------------------ header/clock

@Composable
private fun SceneHeader(
    dash: DashSnapshot,
    battery: BatteryState,
    onOpenPanel: (String?, String?) -> Unit,
    onLock: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 28.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "AFINA CORE",
                color = TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 3.sp,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                "${AppLanguage.t("АФИНА", "AFINA")} · ${dash.version.ifBlank { "CORE" }}",
                color = TextMuted,
                fontSize = 9.sp,
                letterSpacing = 1.2.sp,
                maxLines = 1,
                softWrap = false,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(6.dp).background(if (dash.serverRunning) Mint else Coral, RoundedCornerShape(50)))
            Text(if (dash.serverRunning) "ОНЛАЙН" else "ОФЛАЙН", color = if (dash.serverRunning) Mint else Coral, fontSize = 9.sp, letterSpacing = 1.2.sp)
            if (battery.charging && battery.percent > 0) {
                Text("· ${battery.percent}%", color = TextMuted, fontSize = 9.sp)
            }
            IconButton(onClick = onLock) {
                Icon(Icons.Default.Lock, contentDescription = "Заблокировать Афину", tint = TextMuted)
            }
            IconButton(onClick = { onOpenPanel(null, null) }) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Открыть панель", tint = TextMuted)
            }
        }
    }
}

@Composable
private fun ClockBlock(mode: OledMode, maxSize: TextUnit, showDate: Boolean, seconds: Boolean) {
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    val timeFmt = remember(seconds) {
        DateTimeFormatter.ofPattern(if (seconds) "HH:mm:ss" else "HH:mm", Locale.getDefault())
    }
    val dateFmt = remember(AppLanguage.value) {
        DateTimeFormatter.ofPattern("EEEE, d MMMM", AppLanguage.locale())
    }
    LaunchedEffect(mode, seconds) {
        while (true) {
            val n = LocalDateTime.now()
            now = n
            val msToNext = if (seconds) 1_000L - (n.nano / 1_000_000L) % 1_000L
            else (60L - n.second) * 1_000L - (n.nano / 1_000_000L) % 1_000L
            delay(msToNext.coerceAtLeast(250L))
        }
    }
    val time = remember(now, seconds) { now.format(timeFmt) }
    val date = remember(now) { now.format(dateFmt).replaceFirstChar { it.uppercase() } }
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val charCount = if (seconds) 8f else 5f
        val widthPx = with(density) { maxWidth.toPx() }
        val adaptiveSp = widthPx / (0.62f * charCount * density.density * density.fontScale)
        val size = minOf(maxSize.value, adaptiveSp).coerceAtLeast(18f).sp
        Column(horizontalAlignment = Alignment.Start) {
            Text(
                time,
                color = ClockColor,
                fontSize = size,
                lineHeight = size * 1.02f,
                fontWeight = FontWeight.Light,
                fontFamily = FontFamily.Monospace,
                letterSpacing = (-2).sp,
                maxLines = 1,
                softWrap = false,
            )
            if (showDate) {
                Spacer(Modifier.height(2.dp))
                Text(date, color = Mint, fontSize = 15.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp)
            }
        }
    }
}

@Composable
private fun PageDots(selected: Int, titles: List<String>) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        titles.forEachIndexed { index, title ->
            Row(
                Modifier.padding(horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(if (index == selected) 6.dp else 4.dp)
                        .background(if (index == selected) Mint else Hairline, RoundedCornerShape(50)),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    title.uppercase(Locale("ru")),
                    color = if (index == selected) TextPrimary else TextMuted,
                    fontSize = 8.sp,
                    letterSpacing = 1.sp,
                )
            }
        }
    }
}

@Composable
private fun ShadeOverlay(
    settings: SettingsRegistryView,
    oled: OledController,
    onClose: () -> Unit,
    onOpenPanel: () -> Unit,
) {
    var brightness by remember { mutableFloatStateOf(settings.getFloat("brightness_active")) }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onClose() },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .border(1.dp, Hairline)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("ЯРКОСТЬ", Modifier.weight(1f))
                Text("${(brightness * 100).toInt()}%", color = TextPrimary, fontSize = 13.sp)
                TextButton(onClick = onClose) { Text("Скрыть", color = TextMuted) }
            }
            Slider(
                value = brightness,
                onValueChange = {
                    brightness = it
                    settings.setFloat("brightness_active", it)
                    oled.touch()
                },
                valueRange = 0.02f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = Mint,
                    activeTrackColor = Mint.copy(alpha = 0.7f),
                    inactiveTrackColor = Hairline,
                ),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Панель управления", color = TextMuted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onOpenPanel) { Text("Открыть", color = Mint) }
            }
        }
    }
}

// ------------------------------------------------------------------ small UI

@Composable
private fun HairlineCard(
    modifier: Modifier = Modifier,
    onLongPress: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val base = modifier
        .background(SurfaceBlack)
        .border(1.dp, Hairline, RoundedCornerShape(4.dp))
        .padding(14.dp)
    val pressable = if (onLongPress == null) {
        base
    } else {
        base.combinedClickable(
            interactionSource = interaction,
            indication = null,
            onClick = {},
            onLongClick = onLongPress,
        )
    }
    Column(
        pressable,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        content = content,
    )
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        color = TextMuted,
        fontSize = 9.sp,
        letterSpacing = 1.6.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun MetricCard(title: String, value: String, subtitle: String, accent: Color, modifier: Modifier) {
    Column(
        modifier.background(SurfaceBlack).border(1.dp, Hairline, RoundedCornerShape(4.dp)).padding(12.dp),
    ) {
        SectionLabel(title)
        Text(value, color = accent, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, color = TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ------------------------------------------------------------------ data/helpers

@Composable
private fun stageColor(stage: ServerStage): Color = when (stage) {
    ServerStage.IDLE -> TextMuted
    ServerStage.WAKE, ServerStage.LISTENING -> Mint
    ServerStage.THINKING -> Blue
    ServerStage.TOOL -> Amber
    ServerStage.SPEAKING -> Mint
    ServerStage.CONFIRM -> Amber
    ServerStage.ERROR -> Coral
    ServerStage.CANCELLED -> TextMuted
}

private fun stageLabel(stage: ServerStage): String = when (stage) {
    ServerStage.IDLE -> "Готов"
    ServerStage.WAKE -> "Слушаю"
    ServerStage.LISTENING -> "Слушаю"
    ServerStage.THINKING -> "Думаю"
    ServerStage.TOOL -> "Выполняю"
    ServerStage.SPEAKING -> "Говорю"
    ServerStage.CONFIRM -> "Жду подтверждения"
    ServerStage.ERROR -> "Ошибка"
    ServerStage.CANCELLED -> "Отменено"
}

private fun stageHeadline(state: ServerState): String = when (state.stage) {
    ServerStage.WAKE, ServerStage.LISTENING -> "СЛУШАЮ"
    ServerStage.THINKING -> "ДУМАЮ"
    ServerStage.TOOL -> "${AppLanguage.t("ВЫПОЛНЯЮ", "RUNNING")}: " +
        state.activeTool.ifBlank { AppLanguage.t("ДЕЙСТВИЕ", "ACTION") }
    ServerStage.SPEAKING -> "ГОВОРЮ"
    ServerStage.CONFIRM -> "ЖДУ ПОДТВЕРЖДЕНИЯ"
    ServerStage.ERROR -> "ОШИБКА"
    ServerStage.CANCELLED -> "ОТМЕНЕНО"
    ServerStage.IDLE -> "ГОТОВ"
}

private fun errorText(code: String): String = when {
    code.isBlank() -> "Не удалось выполнить команду"
    code.contains("oauth") || code.contains("email") || code.contains("mail") || code.contains("gmail") ->
        "Нет доступа к почте"
    code.contains("record_permission") || code.contains("microphone") || code.contains("audio_record") ->
        "Нет доступа к микрофону"
    code.contains("asr") || code.contains("speech") -> "Не расслышала команду"
    code.contains("wake_muted") -> "Микрофон выключен"
    code.contains("wake_disabled") -> "Голосовая активация выключена"
    code.contains("confirmation") -> "Подтверждение истекло или отменено"
    code.contains("device_revoked") -> "Устройство отозвано"
    code.contains("asr_failed") -> "Не удалось распознать речь"
    else -> code.replace('_', ' ')
}

private fun loadDash(runtime: AssistantRuntime): DashSnapshot {
    val tts = runtime.speech.ttsGateway.statusJson()
    val llm = runtime.llm.userStatus()
    val speech = runtime.speech.status()
    val cpuset = runCatching { File("/proc/self/cpuset").readText().trim().substringAfterLast('/') }.getOrDefault("")
    fun timing(name: String, key: String): Double =
        runtime.metrics.timing(name)[key] ?: 0.0
    return DashSnapshot(
        serverRunning = runtime.isServerRunning(),
        version = runtime.version,
        address = runtime.boundAddress,
        uptimeS = (System.currentTimeMillis() - runtime.startedAt) / 1000,
        speechReady = speech.asrLoaded && speech.speakerLoaded && speech.ttsLoaded,
        ttsLoaded = tts["loaded"]?.jsonPrimitive?.booleanOrNull == true,
        ttsEngine = tts.str("engine"),
        ttsVoice = tts.str("voice"),
        llmModel = llm.str("model"),
        llmProvider = llm.str("providerId"),
        llmState = llm.str("state"),
        llmFallbackActive = llm["fallbackActive"]?.jsonPrimitive?.booleanOrNull == true,
        llmAutoSelect = llm["autoSelect"]?.jsonPrimitive?.booleanOrNull == true,
        requestP50 = timing("request.total_ms", "p50"),
        requestP95 = timing("request.total_ms", "p95"),
        asrP50 = timing("speech.asr_ms", "p50"),
        asrP95 = timing("speech.asr_ms", "p95"),
        firstDeltaP50 = timing("llm.first_delta_ms", "p50"),
        firstDeltaP95 = timing("llm.first_delta_ms", "p95"),
        firstAudioP50 = timing("wake.first_audio_ms", "p50"),
        firstAudioP95 = timing("wake.first_audio_ms", "p95"),
        toolSelectP50 = timing("tools.select_ms", "p50"),
        toolSelectP95 = timing("tools.select_ms", "p95"),
        devices = runCatching { runtime.store.listDevices().size }.getOrDefault(0),
        queueDepth = runtime.scheduler.queueDepth(),
        cpuset = cpuset,
        cores = Runtime.getRuntime().availableProcessors(),
        traces = runCatching { runtime.traces.listAll(8) }.getOrDefault(emptyList()),
    )
}

private fun readBattery(context: android.content.Context): BatteryState {
    val bm = context.getSystemService(android.content.Context.BATTERY_SERVICE) as? android.os.BatteryManager
        ?: return BatteryState(0, false)
    val percent = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    return BatteryState(percent.coerceIn(0, 100), bm.isCharging)
}

private fun JsonObject.str(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun llmLabel(state: String, fallbackActive: Boolean = false, autoSelect: Boolean = false): String = when {
    fallbackActive -> "РЕЗЕРВ"
    state == "available" -> "ГОТОВА"
    state == "unavailable" -> "НЕТ СВЯЗИ"
    state == "cooling" -> "ПАУЗА"
    state == "quota_exceeded" -> "ЛИМИТ"
    state == "not_configured" -> "НЕТ КЛЮЧА"
    state == "offline" -> "ОФЛАЙН"
    state == "test" -> "ТЕСТ"
    autoSelect -> "АВТО"
    else -> "НЕ ПРОВЕРЕНА"
}

private fun llmColor(state: String, fallbackActive: Boolean = false): Color = when {
    fallbackActive -> Amber
    state == "available" -> Mint
    state == "unavailable" || state == "not_configured" || state == "offline" -> Coral
    state == "cooling" || state == "quota_exceeded" -> Amber
    else -> Blue
}

private fun latencyPair(p50: Double, p95: Double): String {
    if (p50 <= 0.0 && p95 <= 0.0) return "—"
    fun fmt(v: Double): String = when {
        v <= 0.0 -> "—"
        v < 1_000 -> "${v.toInt()} мс"
        else -> String.format(Locale.US, "%.1f с", v / 1000.0)
    }
    return "${fmt(p50)} / ${fmt(p95)}"
}

private fun traceColor(status: String): Color = when (status) {
    "ok", "completed" -> Mint
    "error", "failed" -> Coral
    else -> Amber
}

private fun traceLabel(route: String, model: String): String = when {
    route == "time_now" -> "Время"
    route == "weather_now" -> "Погода"
    route == "timer_local" -> "Таймер"
    route == "llm_fallback" -> "Диалог • $model"
    route.startsWith("memory") -> "Память"
    route.startsWith("device") -> "Устройство"
    route.startsWith("email") || route.contains("mail") -> "Почта"
    route.isNotBlank() -> route
    model.isNotBlank() -> model
    else -> "Запрос"
}

private fun statusLabel(status: String): String = when (status) {
    "ok" -> "Готово"
    "running" -> "Выполняется"
    "needs_confirmation" -> "Подтверждение"
    "denied" -> "Запрещено"
    "cancelled" -> "Отменено"
    "error" -> "Ошибка"
    else -> status.ifBlank { "—" }
}

private fun formatTraceTime(epochMs: Long): String = runCatching {
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()))
}.getOrDefault("--:--")

private fun formatLatency(ms: Long): String = when {
    ms <= 0 -> "—"
    ms < 1_000 -> "$ms мс"
    else -> String.format(Locale.US, "%.1f с", ms / 1000.0)
}

private fun formatUptime(seconds: Long): String {
    val days = seconds / 86_400
    val hours = (seconds % 86_400) / 3_600
    val minutes = (seconds % 3_600) / 60
    return when {
        days > 0 -> "${days}д ${hours}ч"
        hours > 0 -> "${hours}ч ${minutes}м"
        else -> "${minutes}м"
    }
}

private fun formatTimer(ms: Long): String {
    val total = max(0L, ms) / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

// SettingsRegistry is aliased here only to keep the dashboard signature short;
// all values still come from the real SettingsRegistry instance.
private typealias SettingsRegistryView = dev.afina.core.storage.SettingsRegistry
