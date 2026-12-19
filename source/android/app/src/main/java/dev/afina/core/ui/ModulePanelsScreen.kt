@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.afina.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import dev.afina.core.dashboard.PanelEntry
import dev.afina.core.integrations.PanelPayload
import dev.afina.core.integrations.ToolCallResult
import dev.afina.core.integrations.WidgetAccent
import dev.afina.core.integrations.WidgetAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private val PText = Color(0xFFB0BDB4)
private val PMuted = Color(0xFF8FA69B)
private val PBorder = Color(0xFF1D1D1D)
private val PSurface = Color(0xFF0B0B0B)

private fun panelAccent(accent: WidgetAccent): Color = when (accent) {
    WidgetAccent.MINT -> Color(0xFF4FBF8C)
    WidgetAccent.BLUE -> Color(0xFF6E96D8)
    WidgetAccent.AMBER -> Color(0xFFC9A45E)
    WidgetAccent.CORAL -> Color(0xFFD97A6E)
    WidgetAccent.VIOLET -> Color(0xFF9B8CD8)
    WidgetAccent.NEUTRAL -> PMuted
}

private data class PanelPrompt(
    val title: String,
    val message: String,
    val onConfirm: (() -> Unit)? = null,
)

/**
 * Generic host for module-owned management panels (SDK [PanelModule]).
 * The core owns confirmation and layout only; every domain section, line and
 * action comes from the enabled signed module.
 */
@Composable
fun ModulePanelsScreen(runtime: AssistantRuntime) {
    val userId = runtime.currentUser()?.userId ?: runtime.adminUser()?.userId
    val scope = rememberCoroutineScope()
    if (userId == null) {
        Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
            Text("Войдите, чтобы открыть панели модулей.", color = PMuted)
        }
        return
    }
    var entries by remember { mutableStateOf<List<PanelEntry>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var payload by remember { mutableStateOf<PanelPayload?>(null) }
    var loading by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf<PanelPrompt?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    fun reloadPanels() {
        scope.launch {
            val list = withContext(Dispatchers.IO) { runtime.widgets.panels(userId) }
            entries = list
            val key = selected?.takeIf { id -> list.any { it.moduleId == id } }
                ?: list.firstOrNull()?.let { it.moduleId }
            selected = key
        }
    }
    LaunchedEffect(userId) { reloadPanels() }
    LaunchedEffect(selected, refreshKey) {
        val entry = entries.firstOrNull { it.moduleId == selected } ?: run {
            payload = null
            return@LaunchedEffect
        }
        loading = true
        payload = withContext(Dispatchers.IO) { runtime.widgets.renderPanel(userId, entry) }
        loading = false
    }

    fun execute(entry: PanelEntry, action: WidgetAction, confirmed: Boolean, requestId: String) {
        scope.launch {
            val result: ToolCallResult = withContext(Dispatchers.IO) {
                runtime.widgets.runPanelAction(userId, entry.moduleId, action, confirmed, requestId)
            }
            if (result.needsConfirmation && !confirmed) {
                prompt = PanelPrompt(action.label, result.confirmationPrompt ?: result.text) {
                    execute(entry, action, true, requestId)
                }
            } else {
                prompt = PanelPrompt(action.label, result.displayText ?: result.text)
                refreshKey++
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Панели модулей", color = PText, fontSize = 12.sp, letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                reloadPanels()
                refreshKey++
            }) { Text("Обновить", fontSize = 12.sp) }
        }
        if (entries.isEmpty()) {
            Spacer(Modifier.height(24.dp))
            Text("Нет доступных панелей. Установите и включите модуль с панелью управления.", color = PMuted)
        } else {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entries.forEach { entry ->
                    val active = entry.moduleId == selected
                    TextButton(onClick = { selected = entry.moduleId }) {
                        Column {
                            Text(entry.title, color = if (active) panelAccent(WidgetAccent.MINT) else PMuted,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                            if (entry.subtitle.isNotBlank()) Text(entry.subtitle, color = PMuted, fontSize = 11.sp)
                        }
                    }
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            val entry = entries.firstOrNull { it.moduleId == selected }
            if (entry != null) {
                Spacer(Modifier.height(8.dp))
                PanelPayloadView(payload) { action ->
                    execute(entry, action, false, "panel_action_" + UUID.randomUUID())
                }
            }
        }
    }

    prompt?.let { current ->
        AlertDialog(
            onDismissRequest = { prompt = null },
            title = { Text(current.title) },
            text = { Text(current.message) },
            confirmButton = {
                if (current.onConfirm != null) {
                    Button(onClick = {
                        val next = current.onConfirm
                        prompt = null
                        next()
                    }) { Text("Подтвердить") }
                } else {
                    Button(onClick = { prompt = null }) { Text("Закрыть") }
                }
            },
            dismissButton = {
                if (current.onConfirm != null) TextButton(onClick = { prompt = null }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun PanelPayloadView(payload: PanelPayload?, onAction: (WidgetAction) -> Unit) {
    when (payload) {
        null -> Unit
        is PanelPayload.Error -> Text(payload.message, color = Color(0xFFD97A6E))
        is PanelPayload.Cards -> {
            if (payload.cards.isEmpty()) Text("Пока нет данных.", color = PMuted)
            payload.cards.forEach { PanelCard(it, onAction) }
        }
    }
}

@Composable
private fun PanelCard(card: dev.afina.core.integrations.WidgetPayload.Card, onAction: (WidgetAction) -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = PSurface),
    ) {
        Column(Modifier.fillMaxWidth().border(1.dp, PBorder, RoundedCornerShape(14.dp)).padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(card.title, color = PText, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                card.value?.let { Text(it, color = panelAccent(card.accent), fontWeight = FontWeight.Bold, fontSize = 18.sp) }
            }
            card.subtitle?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = panelAccent(card.accent), fontSize = 12.sp)
            }
            card.progress?.let {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { it.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            if (card.lines.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                card.lines.forEach { line ->
                    Text(line, color = PMuted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp))
                }
            }
            if (card.actions.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    card.actions.forEach { action ->
                        if (action.openPage.isNullOrBlank() && !action.tool.isNullOrBlank()) {
                            OutlinedButton(onClick = { onAction(action) }) { Text(action.label, fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    }
}
