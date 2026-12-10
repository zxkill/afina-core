package dev.afina.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.afina.core.BuildConfig
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.setup.SpeechPreparation
import dev.afina.core.setup.UpdateState
import kotlinx.coroutines.launch

@Composable
internal fun SpeechSetupCard(runtime: AssistantRuntime, showReady: Boolean = false) {
    val state by runtime.speechPreparation.collectAsState()
    if (state == SpeechPreparation.Ready && !showReady) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Речевые модели", style = MaterialTheme.typography.titleMedium)
            when (val current = state) {
                SpeechPreparation.Starting, SpeechPreparation.Loading -> Text("Подготавливаю голосовые функции…")
                is SpeechPreparation.Downloading -> {
                    Text("Скачиваю модели · ${current.percent}%")
                    LinearProgressIndicator(progress = { current.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("При первой установке понадобится около 800 МБ трафика. Текстовые команды уже доступны.")
                }
                SpeechPreparation.Ready -> Text("Распознавание и озвучивание готовы")
                is SpeechPreparation.Failed -> {
                    Text(current.detail)
                    OutlinedButton(onClick = runtime::prepareSpeech) { Text("Повторить подготовку речи") }
                }
            }
        }
    }
}

@Composable
internal fun CoreUpdateCard(runtime: AssistantRuntime, message: (String) -> Unit) {
    val updates = runtime.updates
    val state by updates.state.collectAsState()
    val scope = rememberCoroutineScope()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Обновления", style = MaterialTheme.typography.titleMedium)
            Text("Установлена версия ${BuildConfig.VERSION_NAME}")
            if (!updates.supported) {
                Text("Обновления доступны в выпуске с GitHub.")
                return@Column
            }
            when (val current = state) {
                UpdateState.Idle -> Unit
                UpdateState.Checking -> Text("Проверяю GitHub…")
                UpdateState.Current -> Text("Установлена последняя версия")
                UpdateState.NoRelease -> Text("На GitHub пока нет опубликованного выпуска")
                is UpdateState.Failed -> Text(current.detail)
                is UpdateState.Available -> {
                    Text("Доступна версия ${current.release.versionName}")
                    if (current.release.notes.isNotBlank()) Text(current.release.notes.take(500))
                    Button(onClick = { scope.launch { updates.download() } }) { Text("Скачать APK") }
                }
                is UpdateState.Downloading -> {
                    Text("Скачиваю APK · ${current.percent}%")
                    LinearProgressIndicator(progress = { current.percent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                is UpdateState.Ready -> {
                    Text("Версия ${current.release.versionName} готова к установке")
                    Text("При первом обновлении Android может попросить разрешить установку из Афины. После разрешения снова нажмите «Установить».")
                    Button(onClick = {
                        runCatching { updates.openInstaller() }
                            .onFailure { message("Не удалось открыть установщик Android") }
                    }) { Text("Установить") }
                }
            }
            if (state is UpdateState.Idle || state is UpdateState.Current || state is UpdateState.NoRelease || state is UpdateState.Failed) {
                OutlinedButton(onClick = { scope.launch { updates.check() } }) { Text("Проверить обновления") }
            }
        }
    }
}
