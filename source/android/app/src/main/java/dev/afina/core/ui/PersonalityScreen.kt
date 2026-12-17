package dev.afina.core.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.afina.core.app.AssistantRuntime
import dev.afina.core.i18n.LocalUiLanguage
import dev.afina.core.i18n.UiLanguage
import dev.afina.core.personality.PersonalityAction
import dev.afina.core.personality.PersonalityAddress
import dev.afina.core.personality.PersonalityConfig
import dev.afina.core.personality.PersonalityDisagreement
import dev.afina.core.personality.PersonalityEditorState
import dev.afina.core.personality.PersonalityHumor
import dev.afina.core.personality.PersonalityInitiative
import dev.afina.core.personality.PersonalityProfile
import dev.afina.core.personality.PersonalityTone

private data class PersonalityOption<T>(
    val value: T,
    val title: String,
    val subtitle: String,
)

@Composable
fun PersonalityScreen(runtime: AssistantRuntime, message: (String) -> Unit) {
    val language = LocalUiLanguage.current
    fun t(ru: String, en: String): String = if (language == UiLanguage.EN) en else ru
    val initial = remember { runtime.store.loadPersonalityProfile() }
    var editor by remember { mutableStateOf(PersonalityEditorState(initial, initial)) }
    val saved = editor.saved
    val draft = editor.draft
    val dirty = editor.dirty
    fun updateDraft(profile: PersonalityProfile) {
        editor = editor.withDraft(profile)
    }
    val defaults = PersonalityConfig.defaults()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            t("Характер Афины", "Afina's character"),
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            t(
                "Характер общий для Афины на этом устройстве: он действует в голосовом и текстовом диалоге и применяется со следующей реплики. Имена и личные сведения берутся только из контекста текущего пользователя.",
                "The character is shared by Afina on this device: it applies to voice and text dialogue and takes effect from the next turn. Names and personal details come only from the current user's context.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        PersonalityChoice(
            title = t("Обращение", "Address"),
            options = listOf(
                PersonalityOption(
                    PersonalityAddress.INFORMAL,
                    t("На «ты»", "Informal (ты)"),
                    t("«Как ты?», «Скажи» — теплее и ближе.", "“Как ты?”, “Скажи” — warmer and closer."),
                ),
                PersonalityOption(
                    PersonalityAddress.FORMAL,
                    t("На «вы»", "Formal (вы)"),
                    t("«Как вы?», «Скажите» — вежливая дистанция.", "“Как вы?”, “Скажите” — polite distance."),
                ),
            ),
            selected = draft.address,
            onSelect = { updateDraft(draft.copy(address = it)) },
        )

        PersonalityChoice(
            title = t("Тон", "Tone"),
            options = listOf(
                PersonalityOption(
                    PersonalityTone.FRIENDLY,
                    t("Дружелюбный", "Friendly"),
                    t("Тёплый и открытый, без лишних восклицаний и лести.", "Warm and open, without extra exclamations or flattery."),
                ),
                PersonalityOption(
                    PersonalityTone.RESERVED,
                    t("Сдержанный", "Reserved"),
                    t("Спокойный и деловой, без панибратства.", "Calm and business-like, without familiarity."),
                ),
            ),
            selected = draft.tone,
            onSelect = { updateDraft(draft.copy(tone = it)) },
        )

        PersonalityChoice(
            title = t("Возражения", "Disagreement"),
            options = listOf(
                PersonalityOption(
                    PersonalityDisagreement.DIRECT,
                    t("Прямые аргументы", "Direct arguments"),
                    t("Прямо и доброжелательно назвать конкретное возражение.", "State a concrete objection directly and kindly."),
                ),
                PersonalityOption(
                    PersonalityDisagreement.GENTLE,
                    t("Мягкие аргументы", "Gentle arguments"),
                    t("Тактично назвать сомнение и что стоит проверить.", "Tactfully name the concern and what to check."),
                ),
            ),
            selected = draft.disagreement,
            onSelect = { updateDraft(draft.copy(disagreement = it)) },
        )

        PersonalityChoice(
            title = t("Юмор и ирония", "Humor and irony"),
            options = listOf(
                PersonalityOption(
                    PersonalityHumor.LIGHT,
                    t("Лёгкая ирония к месту", "Light irony when appropriate"),
                    t("Добрая шутка в обычном разговоре; без сарказма над человеком.", "A kind joke in ordinary talk; no sarcasm at the person."),
                ),
                PersonalityOption(
                    PersonalityHumor.NONE,
                    t("Без юмора и иронии", "No humor or irony"),
                    t("Спокойно и прямо, без шуток и сарказма.", "Calm and direct, without jokes or sarcasm."),
                ),
            ),
            selected = draft.humor,
            onSelect = { updateDraft(draft.copy(humor = it)) },
        )

        PersonalityChoice(
            title = t("Инициатива в разговоре", "Conversation initiative"),
            options = listOf(
                PersonalityOption(
                    PersonalityInitiative.LOW,
                    t("Сдержанная", "Low"),
                    t("Только необходимые уточнения, без навязанных тем и советов.", "Only necessary clarifications, no imposed topics or advice."),
                ),
                PersonalityOption(
                    PersonalityInitiative.MODERATE,
                    t("Умеренная", "Moderate"),
                    t("Один уместный вопрос или идея в обсуждении.", "One appropriate question or idea in a discussion."),
                ),
                PersonalityOption(
                    PersonalityInitiative.HIGH,
                    t("Активная", "High"),
                    t("Чаще предлагать варианты, но не больше одного вопроса и идеи за ответ.", "Offer options more often, but at most one question and idea per reply."),
                ),
            ),
            selected = draft.initiative,
            onSelect = { updateDraft(draft.copy(initiative = it)) },
        )

        Text(
            t(
                "Советы и вопросы уместны в обсуждении; после действия Афина только коротко сообщает итог. В просьбе «просто выслушай» она не даёт советов.",
                "Advice and questions belong in a discussion; after an action Afina only briefly states the result. If asked to just listen, she gives no advice.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = {
                val next = editor.save(runtime.store)
                editor = next
                message(
                    when (next.action) {
                        PersonalityAction.SAVED -> t(
                            "Характер сохранён. Изменения применятся со следующей реплики.",
                            "Character saved. Changes will apply from the next turn.",
                        )
                        else -> t(
                            "Не удалось сохранить характер. Проверьте хранилище и попробуйте ещё раз.",
                            "Could not save the character. Check storage and try again.",
                        )
                    },
                )
            },
            enabled = dirty,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(t("Сохранить характер", "Save character"))
        }

        OutlinedButton(
            onClick = {
                val next = editor.reset(runtime.store)
                editor = next
                message(
                    when (next.action) {
                        PersonalityAction.RESET -> t(
                            "Возвращены значения по умолчанию.",
                            "Default settings restored.",
                        )
                        else -> t(
                            "Не удалось вернуть значения по умолчанию. Попробуйте ещё раз.",
                            "Could not restore defaults. Try again.",
                        )
                    },
                )
            },
            enabled = saved != defaults || draft != defaults,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(t("Вернуть по умолчанию", "Restore defaults"))
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun <T> PersonalityChoice(
    title: String,
    options: List<PersonalityOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        options.forEach { option ->
            val isSelected = option.value == selected
            Card(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clickable { onSelect(option.value) },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = isSelected,
                        onClick = { onSelect(option.value) },
                    )
                    Column(Modifier.padding(start = 8.dp)) {
                        Text(option.title, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            option.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
