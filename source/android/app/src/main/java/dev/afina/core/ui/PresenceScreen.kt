package dev.afina.core.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.app.CoreApp
import dev.afina.core.i18n.LocalizedContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.withFrameNanos

/**
 * Platform visual presence surface. All styling/room content and privacy
 * filtering come from the enabled module implementing ModuleVisualBridge;
 * local visibility toggles stay device-local and never touch voice/tools.
 */
@Composable
fun PresenceScreen(
    runtime: AssistantRuntime,
    deviceIdOverride: String? = null,
    onBack: (() -> Unit)? = null,
) {
    val deviceId = deviceIdOverride ?: runtime.localDeviceId() ?: "local"
    var userId by remember { mutableStateOf(runtime.currentUser()?.userId.orEmpty()) }
    var locked by remember { mutableStateOf(runtime.isEffectivelyLocked()) }
    val liveSpeech by runtime.liveConversation.visualState.collectAsState()
    var localMode by remember(deviceId) { mutableStateOf(runtime.localPresenceMode(deviceId)) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var gateTick by remember { mutableIntStateOf(0) }
    var frame by remember { mutableStateOf<dev.afina.core.integrations.VisualFrame?>(null) }
    var frameError by remember { mutableStateOf("") }
    var lastFrameKey by remember { mutableStateOf("") }
    var timeMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // Slow trusted-context refresh: lock/user/module revocation clears the old frame; audio frames never reload the scene.
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            userId = runtime.currentUser()?.userId.orEmpty()
            locked = runtime.isEffectivelyLocked()
            gateTick++
        }
    }
    LaunchedEffect(userId, deviceId, refreshKey, locked, gateTick) {
        val contextKey = "$userId|$deviceId|$refreshKey|$locked"
        if (contextKey != lastFrameKey) {
            frame = null
            frameError = ""
            lastFrameKey = contextKey
        }
        if (userId.isBlank() || locked) {
            frame = null
            return@LaunchedEffect
        }
        val next = withContext(Dispatchers.IO) {
            runCatching {
                runtime.presenceFrame(userId, deviceId, dev.afina.core.integrations.VisualSpeechState())
            }.getOrElse {
                frameError = it.javaClass.simpleName
                null
            }
        }
        frame = next
        if (next != null) frameError = ""
    }
    val scene = remember(frame?.sceneJson) { PresenceSceneParser.parse(frame?.sceneJson) }
    val hidden = locked || userId.isBlank() || frame?.visible == false || localMode == "hidden" || scene == null
    val staticMode = frame?.staticMode == true || localMode == "static" || frame?.reducedMotion == true
    val animating = !hidden && !staticMode
    LaunchedEffect(animating, frame?.sceneJson) {
        while (animating) {
            // Keep the same epoch clock base as LiveConversationController event timestamps.
            withFrameNanos { timeMs = System.currentTimeMillis() }
        }
    }
    val visualSpeech = if (staticMode) liveSpeech else runtime.liveConversation.visualAt(timeMs)

    Column(
        Modifier.fillMaxSize().background(Color(0xFF07090C)).verticalScroll(rememberScrollState()).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) TextButton(onClick = onBack) { Text("Назад") }
            Column(Modifier.weight(1f)) {
                Text("Афина рядом", color = Color(0xFFB0BDB4), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Устройство: $deviceId · ${when {
                        locked -> "заблокировано"
                        userId.isBlank() -> "нет активного пользователя"
                        localMode == "hidden" -> "скрыт локально"
                        localMode == "static" -> "статичный режим"
                        else -> "активный режим"
                    }}",
                    color = Color(0xFF8FA69B), fontSize = 12.sp,
                )
            }
            TextButton(onClick = { refreshKey++ }) { Text("Обновить") }
        }
        Spacer(Modifier.height(10.dp))
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1218)),
        ) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(4f / 3f).background(Color(0xFF0A0F14)),
                contentAlignment = Alignment.Center,
            ) {
                if (hidden) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            when {
                                locked -> "Присутствие скрыто: устройство заблокировано"
                                userId.isBlank() -> "Присутствие скрыто: нет активного пользователя"
                                else -> "Аватар скрыт на этом устройстве"
                            },
                            color = Color(0xFFB0BDB4),
                        )
                        Text("Голос и поручения продолжают работать", color = Color(0xFF8FA69B), fontSize = 12.sp)
                    }
                } else if (scene != null) {
                    key(scene) {
                        PresenceViewport(
                            scene = scene,
                            speech = visualSpeech,
                            timeMs = timeMs,
                            staticMode = staticMode,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    Text("Сцена пока не выбрана", color = Color(0xFF8FA69B))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        val sceneTitle = scene?.title ?: frame?.title ?: ""
        val styleId = frame?.styleId ?: ""
        Text(sceneTitle, color = Color(0xFFB0BDB4), fontWeight = FontWeight.Medium)
        Text(
            buildString {
                append("Стиль: ").append(styleId.ifBlank { "—" })
                append(" · ").append(if (liveSpeech.speaking) "говорит" else "слушает")
                if (localMode != "active" || hidden) append(" · видимость ограничена")
                if (frameError.isNotBlank()) append(" · ошибка сцены: ").append(frameError)
            },
            color = Color(0xFF8FA69B), fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                runtime.setLocalPresenceMode(deviceId, "active"); localMode = "active"
            }, enabled = localMode != "active") { Text("Показать") }
            OutlinedButton(onClick = {
                runtime.setLocalPresenceMode(deviceId, "static"); localMode = "static"
            }, enabled = localMode != "static") { Text("Статично") }
            OutlinedButton(onClick = {
                runtime.setLocalPresenceMode(deviceId, "hidden"); localMode = "hidden"
            }, enabled = localMode != "hidden") { Text("Скрыть") }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Видимость локальна для устройства. Голос, жесты-команды и поручения не отключаются; оформление комнаты не меняет статус работы.",
            color = Color(0xFF8FA69B), fontSize = 12.sp,
        )
    }
}

@Composable
fun PresenceViewport(
    scene: PresenceScene,
    speech: dev.afina.core.integrations.VisualSpeechState,
    timeMs: Long,
    staticMode: Boolean,
    modifier: Modifier = Modifier,
) {
    PresenceRenderer.SceneCanvas(
        scene = scene,
        speech = speech,
        timeMs = timeMs,
        modifier = modifier,
        staticMode = staticMode,
    )
}

/** Test/deep-link screen; exported=false, not a user entry point. */
class PresenceActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val device = intent.getStringExtra("device_id")
        setContent {
            CompanionTheme(darkTheme = true) {
                LocalizedContent {
                    PresenceScreen(runtime = CoreApp.runtime, deviceIdOverride = device, onBack = { finish() })
                }
            }
        }
    }
}
