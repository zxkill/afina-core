package dev.afina.core.ui

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Maps technical API exceptions to short, actionable Russian messages. */
fun friendlyError(error: Throwable): String {
    val raw = error.message.orEmpty()
    val lower = raw.lowercase()
    return when {
        lower.contains("invalid credentials") || lower.contains("bad_credentials") ->
            "Неверный пользователь или пароль. Проверьте раскладку и попробуйте снова."
        lower.contains("temporarily locked") || lower.contains("rate_limit") ->
            "Слишком много попыток. Подождите минуту и повторите."
        lower.contains("already exists") || lower.contains("user_exists") ->
            "Пользователь с таким именем уже существует. Выберите другое имя."
        lower.contains("step_up_required") || lower.contains("admin_required") ->
            "Нужно подтвердить пароль администратора."
        lower.contains("not found") || lower.contains("unknown_user") ->
            "Пользователь не найден."
        lower.contains("password") && lower.contains("8") -> "Пароль должен содержать минимум 8 символов."
        lower.contains("unable to resolve host") || lower.contains("llm_unavailable") ||
            lower.contains("connection") || lower.contains("timeout") ->
            "Сервер временно недоступен. Проверьте Wi-Fi и повторите попытку."
        lower.contains("llm_budget") || lower.contains("limit") ->
            "Лимит языковой модели исчерпан. Попробуйте позже."
        raw.isBlank() -> "Не удалось выполнить действие. Повторите попытку."
        else -> raw
    }
}

/** Human-readable mode/model/connection line; never exposes internal intent ids. */
fun llmSummary(status: JsonObject?): String {
    if (status == null) return "Состояние модели неизвестно"
    val mode = status["modeLabel"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
        ?: "Интеллектуальный"
    val model = status["model"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()
    val state = status["state"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()
    val stateText = when (state) {
        "available" -> "модель доступна"
        "unavailable" -> "модель недоступна"
        "not_configured" -> "модель не настроена"
        "quota_exceeded" -> "лимит исчерпан"
        "offline" -> "офлайн"
        "test" -> "тестовая модель"
        else -> "не проверена"
    }
    return listOf(mode, model.takeIf { it.isNotBlank() }, stateText)
        .filterNotNull().joinToString(" • ")
}

/** Clearly marks a probe result as historical instead of presenting it as live. */
fun llmCheckedAt(status: JsonObject?): String {
    val ts = status?.get("checkedAt")?.let {
        runCatching { it.jsonPrimitive.longOrNull }.getOrNull()
    } ?: return "Проверка ещё не выполнялась"
    val age = System.currentTimeMillis() - ts
    val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))
    return if (age <= 10L * 60 * 1000) "Последняя проверка: $time"
    else "Последняя проверка: $time (устарела)"
}
