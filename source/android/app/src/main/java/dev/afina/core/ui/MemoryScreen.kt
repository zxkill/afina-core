package dev.afina.core.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.afina.core.app.LocalApi
import dev.afina.core.memory.MemoryItem
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
fun MemoryScreen(api: LocalApi, message: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<MemoryItem>>(emptyList()) }
    var candidates by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var newFact by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<MemoryItem?>(null) }

    suspend fun reload() {
        loading = true; error = null
        try {
            items = api.memoryItems().items
            candidates = runCatching { api.memoryCandidates() }.getOrDefault(emptyList())
        } catch (e: Throwable) {
            error = e.message ?: "Не удалось загрузить память"
        } finally { loading = false }
    }

    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Память", style = MaterialTheme.typography.headlineMedium)
        Text("Личные записи видны только вам. Изменения требуют вашего подтверждения.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(query, { query = it }, label = { Text("Поиск") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (query.isBlank()) return@Button
                scope.launch {
                    loading = true
                    try {
                        items = api.searchMemory(query).results.map { it.item }
                        if (items.isEmpty()) message("Ничего не найдено.")
                    } catch (e: Throwable) { error = e.message }
                    finally { loading = false }
                }
            }) { Text("Найти") }
            OutlinedButton(onClick = { scope.launch { reload() } }) { Text("Обновить") }
        }
        OutlinedTextField(newFact, { newFact = it }, label = { Text("Новый факт") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            if (newFact.isBlank()) return@Button
            scope.launch {
                loading = true
                try {
                    api.addMemory(newFact.trim())
                    newFact = ""
                    message("Факт сохранён.")
                    reload()
                } catch (e: Throwable) { error = e.message }
                finally { loading = false }
            }
        }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Icon(Icons.Default.Add, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Добавить")
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(8.dp))
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp))
        if (candidates.isNotEmpty()) {
            Text("Предложенные воспоминания", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
            candidates.forEach { c ->
                val id = c["id"]?.jsonPrimitive?.content
                val content = c["content"]?.jsonPrimitive?.content ?: ""
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(content)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                if (id == null) return@TextButton
                                scope.launch {
                                    try { api.approveCandidate(id); message("Воспоминание принято."); reload() }
                                    catch (e: Throwable) { error = e.message }
                                }
                            }) { Text("Принять") }
                            TextButton(onClick = {
                                if (id == null) return@TextButton
                                scope.launch {
                                    try { api.rejectCandidate(id); message("Кандидат отклонён."); reload() }
                                    catch (e: Throwable) { error = e.message }
                                }
                            }) { Text("Отклонить") }
                        }
                    }
                }
            }
        }
        Text("Сохранённые записи", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        if (items.isEmpty() && !loading) {
            Text("Пока нет сохранённых записей.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items.forEach { item ->
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.content, fontWeight = FontWeight.Medium)
                        Text("${item.type} • ${item.origin}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { deleteTarget = item }) {
                        Icon(Icons.Default.Delete, contentDescription = "Удалить")
                    }
                }
            }
        }
    }

    deleteTarget?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Удалить запись?") },
            text = { Text(item.content) },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch {
                        try { api.deleteMemory(item.id); message("Запись удалена."); reload() }
                        catch (e: Throwable) { error = e.message }
                    }
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Отмена") } },
        )
    }
}
