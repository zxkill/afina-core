@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.afina.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.i18n.AppLanguage
import dev.afina.core.integrations.ModuleManifests
import dev.afina.core.integrations.WidgetAccent
import dev.afina.core.integrations.WidgetAction
import dev.afina.core.integrations.WidgetCatalogEntry
import dev.afina.core.integrations.WidgetPayload
import dev.afina.core.integrations.WidgetSize
import dev.afina.core.storage.DashboardScreenRow
import dev.afina.core.storage.DashboardWidgetRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

private val WText = Color(0xFFB0BDB4)
private val WMuted = Color(0xFF8FA69B)
private val WBorder = Color(0xFF1D1D1D)
private val WSurface = Color(0xFF0B0B0B)

private fun accentColor(accent: WidgetAccent): Color = when (accent) {
    WidgetAccent.MINT -> Color(0xFF4FBF8C)
    WidgetAccent.BLUE -> Color(0xFF6E96D8)
    WidgetAccent.AMBER -> Color(0xFFC9A45E)
    WidgetAccent.CORAL -> Color(0xFFD97A6E)
    WidgetAccent.VIOLET -> Color(0xFF9B8CD8)
    WidgetAccent.NEUTRAL -> WMuted
}

private data class ActionPrompt(
    val title: String,
    val message: String,
    val onConfirm: (() -> Unit)? = null,
)

private fun entryFor(list: List<WidgetCatalogEntry>, row: DashboardWidgetRow): WidgetCatalogEntry? =
    list.firstOrNull { entry ->
        when (row.kind) {
            "core" -> entry.kind == "core" && entry.widgetId == row.widgetId
            "provider", "manifest" -> entry.kind == row.kind &&
                entry.moduleId == row.moduleId && entry.widgetId == row.widgetId
            else -> entry.kind == "tool" && entry.moduleId == row.moduleId && entry.toolName == row.toolName
        }
    }

@Composable
fun DashboardWidgets(
    runtime: AssistantRuntime,
    userId: String,
    modifier: Modifier = Modifier,
    onOpenPage: (String) -> Unit = {},
) {
    val repo = runtime.dashboard
    val scope = rememberCoroutineScope()
    var screens by remember { mutableStateOf<List<DashboardScreenRow>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var widgets by remember { mutableStateOf<List<DashboardWidgetRow>>(emptyList()) }
    var available by remember { mutableStateOf<List<WidgetCatalogEntry>>(emptyList()) }
    var edit by remember { mutableStateOf(false) }
    var addOpen by remember { mutableStateOf(false) }
    var settingsRow by remember { mutableStateOf<DashboardWidgetRow?>(null) }
    var screenDialog by remember { mutableStateOf(false) }
    var actionPrompt by remember { mutableStateOf<ActionPrompt?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }

    suspend fun reload() {
        val nextScreens = withContext(Dispatchers.IO) { repo.screens(userId) }
        val current = selected?.takeIf { id -> nextScreens.any { it.screenId == id } }
            ?: nextScreens.firstOrNull()?.screenId
        screens = nextScreens
        selected = current
        available = withContext(Dispatchers.IO) { runtime.widgets.available(userId) }
        widgets = current?.let { withContext(Dispatchers.IO) { repo.widgets(userId, it) } } ?: emptyList()
    }

    LaunchedEffect(userId, reloadKey) { reload() }
    LaunchedEffect(selected) {
        val sid = selected ?: return@LaunchedEffect
        widgets = withContext(Dispatchers.IO) { repo.widgets(userId, sid) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            tick++
        }
    }

    fun refresh() { reloadKey++ }

    fun moveScreen(delta: Int) {
        val sid = selected ?: return
        scope.launch {
            val moved = withContext(Dispatchers.IO) { repo.moveScreen(userId, sid, delta) }
            if (moved) refresh()
        }
    }

    suspend fun executeAction(row: DashboardWidgetRow, action: WidgetAction, confirmed: Boolean) {
        val result = withContext(Dispatchers.IO) {
            runtime.widgets.runAction(userId, row, action, confirmed)
        }
        if (result.needsConfirmation && !confirmed) {
            actionPrompt = ActionPrompt(
                title = action.label,
                message = result.confirmationPrompt ?: result.text,
                onConfirm = { scope.launch { executeAction(row, action, true) } },
            )
        } else {
            actionPrompt = ActionPrompt(action.label, result.text)
            refresh()
        }
    }

    fun runAction(row: DashboardWidgetRow, action: WidgetAction) {
        val page = action.openPage
        if (!page.isNullOrBlank()) {
            onOpenPage(page)
            return
        }
        if (action.tool.isNullOrBlank()) return
        scope.launch { executeAction(row, action, false) }
    }

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Виджеты", color = WText, fontSize = 11.sp, letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            if (edit) {
                TextButton(onClick = { addOpen = true }) { Text("+ Добавить", fontSize = 11.sp) }
            }
            TextButton(onClick = {
                if (!edit) edit = true else {
                    edit = false
                    refresh()
                }
            }) { Text(if (edit) "Готово" else "Изменить", fontSize = 11.sp) }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            screens.forEach { screen ->
                TextButton(onClick = { selected = screen.screenId }) {
                    Text(
                        AppLanguage.translate(screen.name),
                        fontSize = 11.sp,
                        color = if (screen.screenId == selected) accentColor(WidgetAccent.MINT) else WMuted,
                    )
                }
            }
            if (edit) {
                if (screens.size > 1) {
                    TextButton(onClick = { moveScreen(-1) }) { Text("←", fontSize = 13.sp) }
                    TextButton(onClick = { moveScreen(1) }) { Text("→", fontSize = 13.sp) }
                }
                TextButton(onClick = {
                    scope.launch {
                        val screen = withContext(Dispatchers.IO) { repo.addScreen(userId) }
                        selected = screen.screenId
                        refresh()
                    }
                }) { Text("+", fontSize = 15.sp) }
                TextButton(onClick = { screenDialog = true }) { Text("✎", fontSize = 14.sp) }
            }
        }
        if (widgets.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("На этом экране пока нет виджетов", color = WMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { addOpen = true }) { Text("Добавить виджет") }
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Spacer(Modifier.height(2.dp))
                var i = 0
                while (i < widgets.size) {
                    val first = widgets[i]
                    val second = widgets.getOrNull(i + 1)
                    if (first.size == WidgetSize.SMALL.id && second?.size == WidgetSize.SMALL.id) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            WidgetCard(
                                runtime, userId, first, available, edit, tick, Modifier.weight(1f),
                                onMove = { delta -> move(scope, repo, userId, first, delta, ::refresh) },
                                onResize = { resize(scope, repo, userId, first, ::refresh) },
                                onSettings = { settingsRow = first },
                                onRemove = { remove(scope, repo, userId, first, ::refresh) },
                                onAction = { action -> runAction(first, action) },
                            )
                            WidgetCard(
                                runtime, userId, second, available, edit, tick, Modifier.weight(1f),
                                onMove = { delta -> move(scope, repo, userId, second, delta, ::refresh) },
                                onResize = { resize(scope, repo, userId, second, ::refresh) },
                                onSettings = { settingsRow = second },
                                onRemove = { remove(scope, repo, userId, second, ::refresh) },
                                onAction = { action -> runAction(second, action) },
                            )
                        }
                        i += 2
                    } else {
                        WidgetCard(
                            runtime, userId, first, available, edit, tick, Modifier.fillMaxWidth(),
                            onMove = { delta -> move(scope, repo, userId, first, delta, ::refresh) },
                            onResize = { resize(scope, repo, userId, first, ::refresh) },
                            onSettings = { settingsRow = first },
                            onRemove = { remove(scope, repo, userId, first, ::refresh) },
                            onAction = { action -> runAction(first, action) },
                        )
                        i++
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (addOpen) {
        AddWidgetSheet(
            available = available.filter { it.addable },
            onDismiss = { addOpen = false },
            onAdd = { entry, size ->
                val sid = selected
                if (sid != null) {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            repo.addWidget(
                                userId, sid, entry.kind, entry.moduleId, entry.widgetId,
                                entry.toolName, size,
                            )
                        }
                        addOpen = false
                        refresh()
                    }
                }
            },
        )
    }

    settingsRow?.let { row ->
        WidgetSettingsDialog(
            entry = entryFor(available, row),
            row = row,
            onDismiss = { settingsRow = null },
            onSave = { settings ->
                scope.launch {
                    withContext(Dispatchers.IO) { repo.updateSettings(userId, row.instanceId, settings) }
                    settingsRow = null
                    refresh()
                }
            },
        )
    }

    if (screenDialog) {
        ScreenDialog(
            current = screens.firstOrNull { it.screenId == selected }?.name ?: "",
            canDelete = screens.size > 1,
            onDismiss = { screenDialog = false },
            onRename = { name ->
                val sid = selected
                if (sid != null) {
                    scope.launch {
                        withContext(Dispatchers.IO) { repo.renameScreen(userId, sid, name) }
                        screenDialog = false
                        refresh()
                    }
                }
            },
            onDelete = {
                val sid = selected
                if (sid != null) {
                    scope.launch {
                        withContext(Dispatchers.IO) { repo.deleteScreen(userId, sid) }
                        selected = null
                        screenDialog = false
                        refresh()
                    }
                }
            },
        )
    }

    actionPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = { actionPrompt = null },
            title = { Text(prompt.title) },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(prompt.message)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    actionPrompt = null
                    prompt.onConfirm?.invoke()
                }) {
                    Text(
                        if (prompt.onConfirm != null) AppLanguage.t("Подтвердить", "Confirm")
                        else "OK",
                    )
                }
            },
            dismissButton = if (prompt.onConfirm != null) {
                { TextButton(onClick = { actionPrompt = null }) { Text("Отмена") } }
            } else null,
        )
    }
}

private fun move(
    scope: kotlinx.coroutines.CoroutineScope,
    repo: dev.afina.core.dashboard.DashboardRepository,
    userId: String,
    row: DashboardWidgetRow,
    delta: Int,
    onDone: () -> Unit,
) {
    scope.launch {
        withContext(Dispatchers.IO) { repo.moveWidget(userId, row.screenId, row.instanceId, delta) }
        onDone()
    }
}

private fun resize(
    scope: kotlinx.coroutines.CoroutineScope,
    repo: dev.afina.core.dashboard.DashboardRepository,
    userId: String,
    row: DashboardWidgetRow,
    onDone: () -> Unit,
) {
    val next = when (WidgetSize.from(row.size)) {
        WidgetSize.SMALL -> WidgetSize.MEDIUM
        WidgetSize.MEDIUM -> WidgetSize.LARGE
        WidgetSize.LARGE -> WidgetSize.SMALL
    }
    scope.launch {
        withContext(Dispatchers.IO) { repo.resizeWidget(userId, row.instanceId, next) }
        onDone()
    }
}

private fun remove(
    scope: kotlinx.coroutines.CoroutineScope,
    repo: dev.afina.core.dashboard.DashboardRepository,
    userId: String,
    row: DashboardWidgetRow,
    onDone: () -> Unit,
) {
    scope.launch {
        withContext(Dispatchers.IO) { repo.removeWidget(userId, row.instanceId) }
        onDone()
    }
}

@Composable
private fun WidgetCard(
    runtime: AssistantRuntime,
    userId: String,
    row: DashboardWidgetRow,
    available: List<WidgetCatalogEntry>,
    edit: Boolean,
    tick: Int,
    modifier: Modifier,
    onMove: (Int) -> Unit,
    onResize: () -> Unit,
    onSettings: () -> Unit,
    onRemove: () -> Unit,
    onAction: (WidgetAction) -> Unit,
) {
    val entry = entryFor(available, row)
    var payload by remember(row.instanceId, row.size, row.settingsJson) {
        mutableStateOf<WidgetPayload?>(null)
    }
    LaunchedEffect(row.instanceId, row.size, row.settingsJson, tick) {
        while (true) {
            payload = runtime.widgets.render(userId, row).payload
            delay((entry?.refreshSec ?: 300).coerceIn(30, 3600) * 1000L)
        }
    }
    val size = WidgetSize.from(row.size)
    val minHeight = when (size) {
        WidgetSize.SMALL -> 128.dp
        WidgetSize.MEDIUM -> 170.dp
        WidgetSize.LARGE -> 230.dp
    }
    val headerTitle = (payload as? WidgetPayload.Card)?.title?.takeIf { it.isNotBlank() }
        ?: entry?.title
        ?: AppLanguage.translate(row.widgetId ?: "Виджет")
    Column(
        modifier
            .heightIn(min = minHeight)
            .background(WSurface, RoundedCornerShape(18.dp))
            .border(1.dp, WBorder, RoundedCornerShape(18.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                headerTitle,
                color = WMuted,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (edit) {
                EditAction("↑") { onMove(-1) }
                EditAction("↓") { onMove(1) }
                EditAction(size.name.take(1)) { onResize() }
                EditAction("⚙") { onSettings() }
                EditAction("×") { onRemove() }
            }
        }
        Spacer(Modifier.height(6.dp))
        when (val p = payload) {
            null -> Text("…", color = WMuted, fontSize = 20.sp)
            is WidgetPayload.Error -> Text(p.message, color = Color(0xFFD97A6E), fontSize = 11.sp, maxLines = 3)
            is WidgetPayload.Empty -> Text(p.message, color = WMuted, fontSize = 11.sp)
            is WidgetPayload.Card -> {
                p.value?.let {
                    Text(
                        it,
                        color = accentColor(p.accent),
                        fontSize = if (size == WidgetSize.SMALL) 24.sp else 30.sp,
                        fontWeight = FontWeight.Light,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                p.subtitle?.let {
                    Text(
                        it,
                        color = WText,
                        fontSize = if (size == WidgetSize.SMALL) 10.sp else 12.sp,
                        maxLines = if (size == WidgetSize.SMALL) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                p.progress?.let {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { it.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = accentColor(p.accent),
                    )
                }
                val lineLimit = when (size) {
                    WidgetSize.SMALL -> 2
                    WidgetSize.MEDIUM -> 4
                    WidgetSize.LARGE -> 8
                }
                p.lines.take(lineLimit).forEach { line ->
                    Text(
                        line,
                        color = WMuted,
                        fontSize = if (size == WidgetSize.SMALL) 9.sp else 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!edit) {
                    p.actions.take(3).takeIf { it.isNotEmpty() }?.let { actions ->
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            actions.forEach { action ->
                                TextButton(
                                    onClick = { onAction(action) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) {
                                    Text(action.label, fontSize = 10.sp, color = accentColor(p.accent))
                                }
                            }
                        }
                    }
                }
                p.updatedAt?.let { at ->
                    Spacer(Modifier.height(4.dp))
                    val time = java.text.SimpleDateFormat("HH:mm", AppLanguage.locale())
                        .format(java.util.Date(at))
                    Text(
                        "${AppLanguage.t("обновлено", "updated")} $time",
                        color = WMuted,
                        fontSize = 8.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun EditAction(label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
        modifier = Modifier.height(28.dp),
    ) { Text(label, fontSize = 12.sp, color = WMuted) }
}

private fun sizeLabel(size: WidgetSize): String = when (size) {
    WidgetSize.SMALL -> AppLanguage.t("Малый", "Small")
    WidgetSize.MEDIUM -> AppLanguage.t("Средний", "Medium")
    WidgetSize.LARGE -> AppLanguage.t("Большой", "Large")
}

@Composable
private fun AddWidgetSheet(
    available: List<WidgetCatalogEntry>,
    onDismiss: () -> Unit,
    onAdd: (WidgetCatalogEntry, WidgetSize) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(available, query) {
        val q = query.trim()
        if (q.isBlank()) available
        else available.filter {
            it.title.contains(q, true) || it.subtitle.contains(q, true) || (it.moduleId ?: "").contains(q, true)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text("Добавить виджет", style = MaterialTheme.typography.titleLarge)
            Text(
                "Виджеты установленных модулей не добавляются автоматически.",
                color = WMuted,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                query, { query = it },
                placeholder = { Text("Поиск") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.heightIn(max = 520.dp)) {
                items(filtered, key = { it.key }) { entry ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(entry.title, color = WText, fontSize = 14.sp)
                        if (entry.subtitle.isNotBlank()) {
                            Text(entry.subtitle, color = WMuted, fontSize = 11.sp, maxLines = 2)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            entry.sizes.forEach { size ->
                                TextButton(
                                    onClick = { onAdd(entry, size) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp),
                                ) { Text(sizeLabel(size), fontSize = 10.sp) }
                            }
                        }
                    }
                    HorizontalDivider(color = WBorder)
                }
            }
        }
    }
}

@Composable
private fun WidgetSettingsDialog(
    entry: WidgetCatalogEntry?,
    row: DashboardWidgetRow,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val schema = entry?.settingsSchema as? JsonObject
    val properties = schema?.get("properties") as? JsonObject
    val current = remember(row.settingsJson) {
        runCatching { ModuleManifests.json.parseToJsonElement(row.settingsJson) as JsonObject }
            .getOrDefault(JsonObject(emptyMap()))
    }
    val values = remember(properties, current) {
        val map = mutableStateMapOf<String, String>()
        properties?.keys?.forEach { key ->
            map[key] = when (val value = current[key]) {
                is JsonPrimitive -> value.content
                else -> ""
            }
        }
        map
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Настройки виджета") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (properties.isNullOrEmpty()) {
                    Text("У этого виджета нет настроек.", color = WMuted)
                } else {
                    properties.keys.forEach { key ->
                        val prop = properties[key] as? JsonObject
                        val title = (prop?.get("title") as? JsonPrimitive)?.content ?: key
                        val type = (prop?.get("type") as? JsonPrimitive)?.content ?: "string"
                        if (type == "boolean") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(title, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = values[key] == "true",
                                    onCheckedChange = { values[key] = it.toString() },
                                )
                            }
                        } else {
                            OutlinedTextField(
                                values[key].orEmpty(),
                                { values[key] = it },
                                label = { Text(title) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = if (type == "integer" || type == "number") KeyboardType.Number
                                    else KeyboardType.Text,
                                ),
                                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val obj = buildJsonObject {
                    values.forEach { (key, value) ->
                        val prop = properties?.get(key) as? JsonObject
                        val type = (prop?.get("type") as? JsonPrimitive)?.content
                        if (value.isNotBlank() || type == "boolean") {
                            when (type) {
                                "boolean" -> put(key, value.toBoolean())
                                "integer" -> value.toIntOrNull()?.let { put(key, it) }
                                "number" -> value.toDoubleOrNull()?.let { put(key, it) }
                                else -> put(key, value)
                            }
                        }
                    }
                }
                onSave(obj.toString())
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
private fun ScreenDialog(
    current: String,
    canDelete: Boolean,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
) {
    var name by remember(current) { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Экран дашборда") },
        text = {
            Column {
                OutlinedTextField(
                    name, { name = it.take(40) },
                    label = { Text("Название") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (canDelete) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onDelete) { Text("Удалить экран", color = Color(0xFFD97A6E)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onRename(name) }) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
