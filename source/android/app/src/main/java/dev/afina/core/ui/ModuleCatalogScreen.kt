package dev.afina.core.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.afina.core.app.LocalApi
import dev.afina.core.model.CatalogModuleDto
import dev.afina.core.model.CatalogResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ModuleCatalogScreen(api: LocalApi, onInstalled: () -> Unit) {
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<CatalogResponse?>(null) }
    var pending by remember { mutableStateOf<CatalogModuleDto?>(null) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        working = true
        try {
            catalog = api.moduleCatalog()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message = friendlyError(e)
        } finally {
            working = false
        }
    }

    LaunchedEffect(Unit) { reload() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Выберите расширения, которые нужны на этом сервере.")
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        (message ?: catalog?.message)?.let { Text(it) }
        catalog?.modules.orEmpty().forEach { module ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(module.name, style = MaterialTheme.typography.titleMedium)
                    Text(module.description)
                    if (module.installed) {
                        Text("Установлен · ${module.installedVersion ?: module.version}")
                        if (!module.updateAvailable) {
                            OutlinedButton(onClick = { pending = module }, enabled = !working) {
                                Text("Переустановить")
                            }
                        }
                    }
                    if (!module.installed || module.updateAvailable) {
                        Button(onClick = { pending = module }, enabled = !working) {
                            Text(if (module.updateAvailable) "Обновить до ${module.version}" else "Установить")
                        }
                    }
                }
            }
        }
        if (!working && catalog?.modules.isNullOrEmpty()) {
            OutlinedButton(onClick = { scope.launch { message = null; reload() } }) { Text("Повторить") }
        }
        if (catalog?.modules?.any { it.installed } == true) {
            TextButton(onClick = onInstalled) { Text("Открыть установленные модули") }
        }
    }
    pending?.let { module ->
        val action = when {
            module.updateAvailable -> "Обновить"
            module.installed -> "Переустановить"
            else -> "Установить"
        }
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("$action «${module.name}»?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(module.description)
                    val access = module.permissions.mapNotNull {
                        when {
                            it.startsWith("memory.") -> "личная память"
                            it.startsWith("email.") -> "почта"
                            it == "network" -> "сеть"
                            it == "public" -> null
                            else -> it
                        }
                    }.distinct()
                    if (access.isNotEmpty()) Text("Доступы: ${access.joinToString()}")
                }
            },
            confirmButton = {
                Button(onClick = {
                    pending = null
                    scope.launch {
                        working = true
                        try {
                            message = api.installCatalogModule(module.id).message
                            reload()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message = friendlyError(e)
                        } finally {
                            working = false
                        }
                    }
                }) { Text(action) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Отмена") } },
        )
    }
}

@Composable
internal fun PhonePermissionsScreen() {
    val context = LocalContext.current
    val permissions = listOf(
        Triple(Manifest.permission.READ_CALENDAR, "Календарь", "Чтение событий. Для сохранения черновика откроется календарь Android."),
        Triple(Manifest.permission.READ_CONTACTS, "Контакты", "Поиск контактов по имени."),
        Triple(Manifest.permission.CAMERA, "Фонарик", "Android использует разрешение камеры для управления вспышкой."),
    )
    var grants by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        grants = permissions.associate { (permission) ->
            permission to (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Время, дата, заряд и громкость доступны сразу. Будильники и таймеры открывает приложение «Часы».")
        for ((permission, title, detail) in permissions) {
            val allowed = grants[permission] ?: (ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(detail)
                    if (allowed) Text("Разрешено")
                    else OutlinedButton(onClick = { request.launch(permission) }) { Text("Разрешить") }
                }
            }
        }
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        }) { Text("Разрешения Афины в Android") }
    }
}
