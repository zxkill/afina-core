@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.afina.core.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.dashboard.PanelEntry
import dev.afina.core.dashboard.panelKey
import dev.afina.core.dashboard.selectPanelEntry
import dev.afina.core.integrations.PanelPayload
import dev.afina.core.integrations.ToolCallResult
import dev.afina.core.integrations.WidgetAccent
import dev.afina.core.integrations.WidgetAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private fun panelAccent(accent: WidgetAccent): Color = when (accent) {
    WidgetAccent.MINT -> Color(0xFF4FBF8C)
    WidgetAccent.BLUE -> Color(0xFF6E96D8)
    WidgetAccent.AMBER -> Color(0xFFC9A45E)
    WidgetAccent.CORAL -> Color(0xFFD97A6E)
    WidgetAccent.VIOLET -> Color(0xFF9B8CD8)
    WidgetAccent.NEUTRAL -> Color(0xFF8FA69B)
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
 *
 * [initialModuleId]/[initialPanelId] open one selected panel without falling
 * back to a different module. [onBack] and [onOpenModuleSettings] are used by
 * the quick-access navigation; the settings page keeps its original header.
 */
@Composable
fun ModulePanelsScreen(
    runtime: AssistantRuntime,
    initialModuleId: String? = null,
    initialPanelId: String? = null,
    userIdOverride: String? = null,
    onBack: (() -> Unit)? = null,
    onOpenModuleSettings: (() -> Unit)? = null,
) {
    val userId = userIdOverride
        ?: runtime.currentUser()?.userId
        ?: runtime.adminUser()?.userId
    val scope = rememberCoroutineScope()
    if (userId == null) {
        Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Войдите, чтобы открыть панели модулей.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onBack != null) Button(onClick = onBack) { Text("Назад") }
            }
        }
        return
    }

    var entries by remember { mutableStateOf<List<PanelEntry>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    var payload by remember { mutableStateOf<PanelPayload?>(null) }
    var loading by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf<PanelPrompt?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    val visibleEntries = remember(entries, initialModuleId) {
        if (initialModuleId.isNullOrBlank()) entries
        else entries.filter { it.moduleId == initialModuleId }
    }
    val selectedEntry = visibleEntries.firstOrNull { panelKey(it) == selectedKey }

    LaunchedEffect(userId, initialModuleId, initialPanelId, refreshKey) {
        val list = withContext(Dispatchers.IO) { runtime.widgets.panels(userId) }
        entries = list
        val visible = if (initialModuleId.isNullOrBlank()) list
        else list.filter { it.moduleId == initialModuleId }
        val current = selectedKey?.let { key -> visible.firstOrNull { panelKey(it) == key } }
        val candidate = current ?: if (initialModuleId.isNullOrBlank()) {
            list.firstOrNull()
        } else {
            selectPanelEntry(list, initialModuleId, initialPanelId)
        }
        selectedKey = candidate?.let { panelKey(it) }
        loaded = true
    }

    LaunchedEffect(selectedEntry, refreshKey) {
        val entry = selectedEntry
        if (entry == null) {
            payload = null
            return@LaunchedEffect
        }
        loading = true
        payload = null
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

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Назад")
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (onBack != null) "Панель модуля" else "Панели модулей",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                val headerDetail = selectedEntry?.let { entry ->
                    entry.title + if (entry.subtitle.isNotBlank()) " · ${entry.subtitle}" else ""
                } ?: initialModuleId?.let { id ->
                    runtime.toolRuntime.module(id)?.manifest?.name.orEmpty()
                }.orEmpty()
                if (headerDetail.isNotBlank()) {
                    Text(
                        headerDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        "Модули с собственной панелью управления",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            TextButton(onClick = { refreshKey++ }) { Text("Обновить", fontSize = 12.sp) }
        }

        if (!loaded) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 10.dp))
        }

        if (loaded && visibleEntries.isEmpty()) {
            Spacer(Modifier.height(18.dp))
            Text(
                if (!initialModuleId.isNullOrBlank()) {
                    "Модуль отключён, удалён или у него нет доступной панели."
                } else {
                    "Нет доступных панелей. Установите и включите модуль с панелью управления."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!initialModuleId.isNullOrBlank()) {
                runtime.toolRuntime.module(initialModuleId)?.manifest?.description
                    ?.takeIf { it.isNotBlank() }
                    ?.let { description ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onBack != null) Button(onClick = onBack) { Text("Назад") }
                if (onOpenModuleSettings != null) {
                    OutlinedButton(onClick = onOpenModuleSettings) { Text("Настройки модулей") }
                }
            }
        } else if (loaded) {
            if (visibleEntries.size > 1) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    visibleEntries.forEach { entry ->
                        val active = panelKey(entry) == selectedKey
                        FilterChip(
                            selected = active,
                            onClick = { selectedKey = panelKey(entry) },
                            label = {
                                Column {
                                    Text(entry.title, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                                    if (entry.subtitle.isNotBlank()) {
                                        Text(entry.subtitle, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            },
                        )
                    }
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            if (selectedEntry != null) {
                Spacer(Modifier.height(4.dp))
                PanelPayloadView(payload) { action ->
                    execute(selectedEntry, action, false, "panel_action_" + UUID.randomUUID())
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
            if (payload.cards.isEmpty()) {
                Text("Пока нет данных.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            payload.cards.forEach { PanelCard(it, onAction) }
        }
    }
}

@Composable
private fun PanelCard(card: dev.afina.core.integrations.WidgetPayload.Card, onAction: (WidgetAction) -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    card.title,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                card.value?.let {
                    Text(
                        it,
                        color = panelAccent(card.accent),
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                    )
                }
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
                    Text(
                        line,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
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
