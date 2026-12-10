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
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.model.IntegrationDto
import dev.afina.core.model.QuickTimerState
import dev.afina.core.model.ServerStage
import dev.afina.core.model.ServerState
import dev.afina.core.observability.RequestTrace
import dev.afina.core.skills.WeatherSkill
import dev.afina.core.storage.TaskRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    val devices: Int = 0,
    val queueDepth: Int = 0,
    val cpuset: String = "",
    val cores: Int = 0,
    val traces: List<RequestTrace> = emptyList(),
)

private data class BatteryState(val percent: Int, val charging: Boolean)

private data class ReminderSnapshot(
    val taskId: String,
    val text: String,
    val at: Long,
    val ownerUserId: String?,
)

private data class MailSnapshot(val name: String, val issue: String?, val authorized: Boolean)

private enum class ScenePage(val title: String) {
    NOW("Сейчас"),
    ACTIVITY("Активность"),
    HOME("Дом"),
}

// ------------------------------------------------------------------ entry

@Composable
fun DashboardScreen(
    runtime: AssistantRuntime,
    oled: OledController,
    onOpenPanel: (String?, String?) -> Unit,
) {
    val context = LocalContext.current
    val settings = runtime.settings
    var dash by remember { mutableStateOf(DashSnapshot()) }
    var weather by remember { mutableStateOf<WeatherSkill.WeatherSnapshot?>(null) }
    var weatherError by remember { mutableStateOf(false) }
    var reminder by remember { mutableStateOf<ReminderSnapshot?>(null) }
    var mail by remember { mutableStateOf<MailSnapshot?>(null) }
    var battery by remember { mutableStateOf(BatteryState(0, false)) }
    var weatherRefresh by remember { mutableIntStateOf(0) }
    var shadeOpen by remember { mutableStateOf(false) }
    val wakeRequest by runtime.displayWakeRequest.collectAsState()
    val serverState by runtime.serverState.collectAsState()
    val quickTimer by runtime.quickTimer.collectAsState()
    val wake by runtime.wakeState.collectAsState()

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
    LaunchedEffect(Unit) {
        while (true) {
            reminder = withContext(Dispatchers.IO) { loadReminder(runtime) }
            mail = withContext(Dispatchers.IO) { loadMail(runtime) }
            delay(15_000)
        }
    }
    LaunchedEffect(weatherRefresh, oled.mode) {
        if (oled.mode == OledMode.NIGHT) return@LaunchedEffect
        weatherError = false
        val result = runCatching { runtime.weather.snapshot("Магнитогорск") }
        weather = result.getOrNull()
        weatherError = result.isFailure
        if (weatherRefresh > 0) return@LaunchedEffect
        while (true) {
            delay(settings.getInt("weather_refresh_min") * 60_000L)
            val next = runCatching { runtime.weather.snapshot("Магнитогорск") }
            weather = next.getOrNull()
            weatherError = next.isFailure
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
                OledMode.ACTIVE -> ActiveScene(
                    runtime = runtime,
                    settings = settings,
                    oled = oled,
                    dash = dash,
                    state = serverState,
                    timer = quickTimer,
                    weather = weather,
                    weatherError = weatherError,
                    reminder = reminder,
                    mail = mail,
                    battery = battery,
                    onOpenPanel = onOpenPanel,
                    onWeatherRefresh = { weatherRefresh++ },
                )
                OledMode.IDLE -> IdleScene(settings, oled, serverState)
                OledMode.NIGHT -> NightScene(settings, oled, serverState)
                OledMode.OFF -> Unit
            }
        }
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
    }

    PinPromptDialog(runtime)
}

// ------------------------------------------------------------------ scene

@Composable
private fun ActiveScene(
    runtime: AssistantRuntime,
    settings: SettingsRegistryView,
    oled: OledController,
    dash: DashSnapshot,
    state: ServerState,
    timer: QuickTimerState,
    weather: WeatherSkill.WeatherSnapshot?,
    weatherError: Boolean,
    reminder: ReminderSnapshot?,
    mail: MailSnapshot?,
    battery: BatteryState,
    onOpenPanel: (String?, String?) -> Unit,
    onWeatherRefresh: () -> Unit,
) {
    val pager = rememberPagerState(pageCount = { ScenePage.entries.size })
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        Column(Modifier.fillMaxSize()) {
            SceneHeader(dash, battery, onOpenPanel)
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
                        timer = timer,
                        weather = weather,
                        weatherError = weatherError,
                        reminder = reminder,
                        mail = mail,
                        battery = battery,
                        onOpenPanel = onOpenPanel,
                        onWeatherRefresh = onWeatherRefresh,
                    )
                    ScenePage.ACTIVITY -> ActivityPage(dash, state, onOpenPanel)
                    ScenePage.HOME -> HomePage(
                        state = state,
                        timer = timer,
                        weather = weather,
                        weatherError = weatherError,
                        reminder = reminder,
                        mail = mail,
                        dash = dash,
                        onWeatherRefresh = onWeatherRefresh,
                        onOpenPanel = onOpenPanel,
                    )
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
    timer: QuickTimerState,
    weather: WeatherSkill.WeatherSnapshot?,
    weatherError: Boolean,
    reminder: ReminderSnapshot?,
    mail: MailSnapshot?,
    battery: BatteryState,
    onOpenPanel: (String?, String?) -> Unit,
    onWeatherRefresh: () -> Unit,
) {
    val startListening = {
        if (!runtime.requestManualListen()) {
            runtime.updateServerState(
                stage = ServerStage.ERROR,
                error = if (runtime.settings.getBool("wake_mute")) "wake_muted" else "wake_disabled",
            )
        }
    }
    val interaction = remember { MutableInteractionSource() }
    val cards = activeCards(state, timer, reminder, mail, weather)
    if (wide) {
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .clickable(interactionSource = interaction, indication = null) { startListening() },
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(
                Modifier.weight(0.9f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                Spacer(Modifier.height(8.dp))
                ClockBlock(
                    OledMode.ACTIVE,
                    if (wide) 98.sp else 72.sp,
                    showDate = true,
                    seconds = settings.getBool("clock_seconds"),
                )
                StageLine(state, onStop = { runtime.stopAnswer() })
                Text(
                    "Коснитесь сцены, чтобы сказать",
                    color = TextMuted,
                    fontSize = 11.sp,
                    letterSpacing = 0.5.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (battery.charging) "НА ЗАРЯДКЕ ${battery.percent}%" else "БАТАРЕЯ ${battery.percent}%",
                    color = TextMuted,
                    fontSize = 10.sp,
                    letterSpacing = 1.sp,
                )
            }
            Column(
                Modifier.weight(1.2f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Spacer(Modifier.height(8.dp))
                DialogueCard(state, onOpenPanel)
                cards.take(2).forEach { card ->
                    when (card) {
                        CardKind.TIMER -> TimerCard(timer, runtime) { onOpenPanel(null, null) }
                        CardKind.REMINDER -> reminder?.let { ReminderCard(it, runtime, onOpenPanel) }
                        CardKind.MAIL -> mail?.let { MailCard(it, onOpenPanel) }
                        CardKind.WEATHER -> WeatherCard(weather, weatherError, onWeatherRefresh) { onOpenPanel(null, "display") }
                        CardKind.ERROR -> ErrorCard(state, onOpenPanel)
                    }
                }
            }
        }
    } else {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 8.dp)
                .clickable(interactionSource = interaction, indication = null) { startListening() },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ClockBlock(
                OledMode.ACTIVE,
                69.sp,
                showDate = true,
                seconds = settings.getBool("clock_seconds"),
            )
            StageLine(state, onStop = { runtime.stopAnswer() }, onStartListen = startListening)
            DialogueCard(state, onOpenPanel)
            cards.take(1).forEach { card ->
                when (card) {
                    CardKind.TIMER -> TimerCard(timer, runtime) { onOpenPanel(null, null) }
                    CardKind.REMINDER -> reminder?.let { ReminderCard(it, runtime, onOpenPanel) }
                    CardKind.MAIL -> mail?.let { MailCard(it, onOpenPanel) }
                    CardKind.WEATHER -> WeatherCard(weather, weatherError, onWeatherRefresh) { onOpenPanel(null, "display") }
                    CardKind.ERROR -> ErrorCard(state, onOpenPanel)
                }
            }
            Text(
                if (battery.charging) "НА ЗАРЯДКЕ ${battery.percent}%" else "БАТАРЕЯ ${battery.percent}%",
                color = TextMuted,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
            )
        }
    }
}

private enum class CardKind { TIMER, REMINDER, MAIL, WEATHER, ERROR }

private fun activeCards(
    state: ServerState,
    timer: QuickTimerState,
    reminder: ReminderSnapshot?,
    mail: MailSnapshot?,
    weather: WeatherSkill.WeatherSnapshot?,
): List<CardKind> = buildList {
    if (timer.status == "running" || timer.status == "finished") add(CardKind.TIMER)
    if (state.stage == ServerStage.ERROR) add(CardKind.ERROR)
    if (reminder != null) add(CardKind.REMINDER)
    if (mail?.issue != null) add(CardKind.MAIL)
    if (weather != null) add(CardKind.WEATHER)
}

// ------------------------------------------------------------------ activity

@Composable
private fun ActivityPage(
    dash: DashSnapshot,
    state: ServerState,
    onOpenPanel: (String?, String?) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Text("АКТИВНОСТЬ", color = TextMuted, fontSize = 11.sp, letterSpacing = 2.sp)
        Text(
            "${dash.version.ifBlank { "JARVIS CORE" }} · ${formatUptime(dash.uptimeS)}",
            color = TextPrimary,
            fontSize = 14.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCard("УСТРОЙСТВА", "${dash.devices}", "сопряжено", Blue, Modifier.weight(1f))
            MetricCard("ОЧЕРЕДЬ", "${dash.queueDepth}", "задач", Amber, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCard("МОДЕЛЬ", llmLabel(dash.llmState), dash.llmModel.ifBlank { "не настроена" }, llmColor(dash.llmState), Modifier.weight(1f))
            MetricCard("ГОЛОС", if (dash.ttsLoaded) "ГОТОВ" else "ЗАГРУЗКА", dash.ttsVoice.ifBlank { "—" }, if (dash.ttsLoaded) Mint else Amber, Modifier.weight(1f))
        }
        MetricCard("ПРОЦЕССОР", dash.cpuset.ifBlank { "—" }, "${dash.cores} ядер", Amber, Modifier.fillMaxWidth())
        ActivityList(dash.traces, onOpenPanel)
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ActivityList(traces: List<RequestTrace>, onOpenPanel: (String?, String?) -> Unit) {
    HairlineCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("ПОСЛЕДНИЕ КОМАНДЫ", Modifier.weight(1f))
            TextButton(onClick = { onOpenPanel("journal", null) }) { Text("Журнал") }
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
                        "${formatTraceTime(trace.createdAt)} · ${statusLabel(trace.status)} · ${formatLatency(trace.totalMs)}",
                        color = TextMuted,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------ home

@Composable
private fun HomePage(
    state: ServerState,
    timer: QuickTimerState,
    weather: WeatherSkill.WeatherSnapshot?,
    weatherError: Boolean,
    reminder: ReminderSnapshot?,
    mail: MailSnapshot?,
    dash: DashSnapshot,
    onWeatherRefresh: () -> Unit,
    onOpenPanel: (String?, String?) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Text("ДОМ", color = TextMuted, fontSize = 11.sp, letterSpacing = 2.sp)
        if (timer.status == "running" || timer.status == "finished") TimerCard(timer, null) { onOpenPanel(null, null) }
        reminder?.let { ReminderCard(it, null, onOpenPanel) }
        mail?.let { MailCard(it, onOpenPanel) }
        WeatherCard(weather, weatherError, onWeatherRefresh) { onOpenPanel(null, "display") }
        HairlineCard(Modifier.fillMaxWidth()) {
            SectionLabel("УСТРОЙСТВО")
            Text(dash.version.ifBlank { "JARVIS CORE" }, color = TextPrimary, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
            Text("${dash.address}:8443 · ${formatUptime(dash.uptimeS)}", color = TextMuted, fontSize = 11.sp)
            Text("Состояние: ${stageLabel(state.stage)} · модель ${llmLabel(dash.llmState)}", color = TextMuted, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onOpenPanel(null, null) }) { Text("Панель") }
                TextButton(onClick = { onOpenPanel("journal", null) }) { Text("Журнал") }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

// ------------------------------------------------------------------ cards

@Composable
private fun DialogueCard(state: ServerState, onOpenPanel: (String?, String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    HairlineCard(Modifier.fillMaxWidth()) {
        SectionLabel("ВЫ СКАЗАЛИ")
        Text(
            state.lastPhrase.ifBlank { "Скажите «Афина…» или коснитесь сцены." },
            color = if (state.lastPhrase.isBlank()) TextMuted else TextPrimary,
            fontSize = 17.sp,
            lineHeight = 22.sp,
            maxLines = if (expanded) 12 else 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable { expanded = !expanded },
        )
        Spacer(Modifier.height(6.dp))
        SectionLabel("АФИНА")
        Text(
            state.lastReply.ifBlank { "Готова помочь." },
            color = if (state.lastReply.isBlank()) TextMuted else ClockColor,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            maxLines = if (expanded) 16 else 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable { expanded = !expanded },
        )
        if (state.stage == ServerStage.ERROR) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(errorText(state.errorCode), color = Coral, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { onOpenPanel("journal", null) }) { Text("Подробнее") }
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
    val color = stageColor(state.stage)
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (state.stage) {
            ServerStage.THINKING -> PulseDot(color)
            ServerStage.WAKE, ServerStage.LISTENING -> LevelBar(state.micLevel, color, 74.dp)
            ServerStage.SPEAKING -> LevelBar(state.ttsLevel, color, 74.dp)
            else -> Box(Modifier.size(7.dp).background(color, RoundedCornerShape(50)))
        }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stageHeadline(state),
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

@Composable
private fun TimerCard(
    timer: QuickTimerState,
    runtime: AssistantRuntime?,
    onLongPress: (() -> Unit)? = null,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timer.endsAt, timer.paused, timer.status) {
        while (timer.status == "running" && !timer.paused) {
            now = System.currentTimeMillis()
            delay(250)
        }
        now = System.currentTimeMillis()
    }
    val remaining = when {
        timer.status == "finished" -> 0L
        timer.paused -> timer.remainingMs
        else -> (timer.endsAt - now).coerceAtLeast(0L)
    }
    val active = timer.status == "running" || timer.status == "finished"
    if (!active) return
    HairlineCard(Modifier.fillMaxWidth(), onLongPress = onLongPress) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("ТАЙМЕР", Modifier.weight(1f))
            Text(if (timer.status == "finished") "ГОТОВО" else if (timer.paused) "ПАУЗА" else "ИДЁТ", color = if (timer.status == "finished") Mint else Amber, fontSize = 10.sp, letterSpacing = 1.sp)
        }
        Text(
            if (timer.status == "finished") "00:00" else formatTimer(remaining),
            color = if (timer.status == "finished") Mint else ClockColor,
            fontSize = 42.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Light,
            letterSpacing = (-1).sp,
        )
        Text(timer.label, color = TextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (runtime != null && timer.status == "running") {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { if (timer.paused) runtime.resumeQuickTimer() else runtime.pauseQuickTimer() }) {
                    Text(if (timer.paused) "Продолжить" else "Пауза", color = TextPrimary)
                }
                TextButton(onClick = { runtime.addQuickTimerMinute() }) { Text("+1 мин", color = TextPrimary) }
                TextButton(onClick = { runtime.cancelQuickTimer() }) { Text("Отмена", color = Coral) }
            }
        } else if (runtime != null && timer.status == "finished") {
            TextButton(onClick = { runtime.cancelQuickTimer() }) { Text("Скрыть", color = TextMuted) }
        }
    }
}

@Composable
private fun ReminderCard(
    reminder: ReminderSnapshot,
    runtime: AssistantRuntime?,
    onOpenPanel: (String?, String?) -> Unit,
) {
    HairlineCard(Modifier.fillMaxWidth(), onLongPress = { onOpenPanel(null, null) }) {
        SectionLabel("НАПОМИНАНИЕ")
        Text(reminder.text, color = TextPrimary, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(formatReminderTime(reminder.at), color = Amber, fontSize = 12.sp)
        if (runtime != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    runtime.store.markTaskDone(reminder.taskId)
                }) { Text("Готово", color = Mint) }
                TextButton(onClick = {
                    val payload = runtime.store.listTasks(reminder.ownerUserId, "reminder")
                        .firstOrNull { it.taskId == reminder.taskId }?.payload ?: "{}"
                    runtime.store.cancelTask(reminder.taskId, reminder.ownerUserId)
                    runtime.store.scheduleTask(
                        reminder.ownerUserId, "reminder", payload, 3,
                        System.currentTimeMillis() + 10 * 60_000,
                        System.currentTimeMillis() + 70 * 60_000, 3,
                    )
                    runtime.scheduler.wake()
                }) { Text("+10 мин", color = TextPrimary) }
            }
        }
    }
}

@Composable
private fun MailCard(mail: MailSnapshot, onOpenPanel: (String?, String?) -> Unit) {
    HairlineCard(Modifier.fillMaxWidth(), onLongPress = { onOpenPanel(null, "integrations") }) {
        SectionLabel("ПОЧТА")
        Text(
            mail.issue ?: if (mail.authorized) "Подключена" else "Не подключена",
            color = if (mail.issue != null) Amber else Mint,
            fontSize = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (mail.issue != null) {
            TextButton(onClick = { onOpenPanel(null, "integrations") }) { Text("Подключить", color = Mint) }
        }
    }
}

@Composable
private fun ErrorCard(state: ServerState, onOpenPanel: (String?, String?) -> Unit) {
    HairlineCard(Modifier.fillMaxWidth(), onLongPress = { onOpenPanel("journal", null) }) {
        SectionLabel("ПРИЧИНА")
        Text(errorText(state.errorCode), color = Coral, fontSize = 16.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = { onOpenPanel("journal", null) }) { Text("Подробнее в Журнале", color = Mint) }
    }
}

@Composable
private fun WeatherCard(
    weather: WeatherSkill.WeatherSnapshot?,
    error: Boolean,
    onRefresh: () -> Unit,
    onLongPress: (() -> Unit)? = null,
) {
    HairlineCard(Modifier.fillMaxWidth(), onLongPress = onLongPress) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("ПОГОДА", Modifier.weight(1f))
            IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, contentDescription = "Обновить", tint = TextMuted) }
        }
        if (weather == null) {
            Text(if (error) "Нет данных" else "Загружаю…", color = if (error) Coral else TextMuted, fontSize = 20.sp)
            Text("Магнитогорск", color = TextMuted, fontSize = 11.sp)
        } else {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("${weather.temperature}°", color = TextPrimary, fontSize = 34.sp, fontWeight = FontWeight.Light)
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(weather.condition.ifBlank { "—" }, color = TextPrimary, fontSize = 15.sp)
                    Text("ощущается ${weather.feelsLike ?: "—"}°", color = TextMuted, fontSize = 11.sp)
                }
            }
            Text(
                "Магнитогорск · ${weather.minToday ?: "—"}…${weather.maxToday ?: "—"}°",
                color = TextMuted,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
                    stageLabel(state.stage).uppercase(Locale("ru")),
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
private fun SceneHeader(dash: DashSnapshot, battery: BatteryState, onOpenPanel: (String?, String?) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 28.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "JARVIS CORE",
                color = TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 3.sp,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                "АФИНА · ${dash.version.ifBlank { "CORE" }}",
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
    val dateFmt = remember { DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale("ru")) }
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
    ServerStage.TOOL -> "ВЫПОЛНЯЮ: ${state.activeTool.ifBlank { "ДЕЙСТВИЕ" }}".uppercase(Locale("ru"))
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
        devices = runCatching { runtime.store.listDevices().size }.getOrDefault(0),
        queueDepth = runtime.scheduler.queueDepth(),
        cpuset = cpuset,
        cores = Runtime.getRuntime().availableProcessors(),
        traces = runCatching { runtime.traces.listAll(8) }.getOrDefault(emptyList()),
    )
}

private fun loadReminder(runtime: AssistantRuntime): ReminderSnapshot? {
    val now = System.currentTimeMillis()
    val task: TaskRecord = runtime.store.listTasks(null, "reminder", activeOnly = true)
        .filter { it.scheduledAt > now - 60_000 }
        .minByOrNull { it.scheduledAt } ?: return null
    val text = runCatching {
        Json.parseToJsonElement(task.payload).jsonObject["text"]?.jsonPrimitive?.contentOrNull
    }.getOrNull().orEmpty().ifBlank { "Напоминание" }
    return ReminderSnapshot(task.taskId, text.take(160), task.scheduledAt, task.ownerUserId)
}

private fun loadMail(runtime: AssistantRuntime): MailSnapshot? {
    val userId = runtime.adminUser()?.userId ?: return null
    val module: IntegrationDto = runtime.integrations.list(userId)
        .firstOrNull { it.category == "email" || it.id.contains("email", true) } ?: return null
    val issue = when {
        !module.enabled -> "Отключена"
        module.oauthSupported && !module.authorized -> "Требуется вход в аккаунт"
        !module.lastError.isNullOrBlank() -> module.lastError
        else -> null
    }
    return MailSnapshot(module.name, issue, module.authorized)
}

private fun readBattery(context: android.content.Context): BatteryState {
    val bm = context.getSystemService(android.content.Context.BATTERY_SERVICE) as? android.os.BatteryManager
        ?: return BatteryState(0, false)
    val percent = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    return BatteryState(percent.coerceIn(0, 100), bm.isCharging)
}

private fun JsonObject.str(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun llmLabel(state: String): String = when (state) {
    "available" -> "ГОТОВА"
    "unavailable" -> "НЕТ СВЯЗИ"
    "quota_exceeded" -> "ЛИМИТ"
    "not_configured" -> "НЕТ КЛЮЧА"
    "offline" -> "ОФЛАЙН"
    "test" -> "ТЕСТ"
    else -> "НЕ ПРОВЕРЕНА"
}

private fun llmColor(state: String): Color = when (state) {
    "available" -> Mint
    "unavailable", "not_configured", "offline" -> Coral
    "quota_exceeded" -> Amber
    else -> Blue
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
    route.startsWith("shopping") -> "Покупки"
    route.startsWith("reminder") -> "Напоминание"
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

private fun formatReminderTime(at: Long): String = runCatching {
    LocalDateTime.ofInstant(Instant.ofEpochMilli(at), ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale("ru")))
}.getOrDefault("—")

// SettingsRegistry is aliased here only to keep the dashboard signature short;
// all values still come from the real SettingsRegistry instance.
private typealias SettingsRegistryView = dev.afina.core.storage.SettingsRegistry
