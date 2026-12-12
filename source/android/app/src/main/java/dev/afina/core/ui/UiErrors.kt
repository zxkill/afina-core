package dev.afina.core.ui

import dev.afina.core.i18n.AppLanguage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.text.SimpleDateFormat
import java.util.Date

/** Maps technical API exceptions to short, actionable messages. */
fun friendlyError(error: Throwable): String {
    val raw = error.message.orEmpty()
    val lower = raw.lowercase()
    return when {
        lower.contains("invalid credentials") || lower.contains("bad_credentials") ->
            AppLanguage.t(
                "Неверный пользователь или пароль. Проверьте раскладку и попробуйте снова.",
                "Wrong user or password. Check the keyboard layout and try again.",
            )
        lower.contains("temporarily locked") || lower.contains("rate_limit") ->
            AppLanguage.t(
                "Слишком много попыток. Подождите минуту и повторите.",
                "Too many attempts. Wait a minute and try again.",
            )
        lower.contains("already exists") || lower.contains("user_exists") ->
            AppLanguage.t(
                "Пользователь с таким именем уже существует. Выберите другое имя.",
                "A user with this name already exists. Choose another name.",
            )
        lower.contains("step_up_required") || lower.contains("admin_required") ->
            AppLanguage.t(
                "Нужно подтвердить пароль администратора.",
                "Confirm the administrator password.",
            )
        lower.contains("not found") || lower.contains("unknown_user") ->
            AppLanguage.t("Пользователь не найден.", "User not found.")
        lower.contains("password") && lower.contains("8") ->
            AppLanguage.t(
                "Пароль должен содержать минимум 8 символов.",
                "The password must contain at least 8 characters.",
            )
        lower.contains("unable to resolve host") || lower.contains("llm_unavailable") ||
            lower.contains("connection") || lower.contains("timeout") ->
            AppLanguage.t(
                "Сервер временно недоступен. Проверьте Wi-Fi и повторите попытку.",
                "The server is temporarily unavailable. Check Wi-Fi and try again.",
            )
        lower.contains("llm_budget") || lower.contains("limit") ->
            AppLanguage.t(
                "Лимит языковой модели исчерпан. Попробуйте позже.",
                "The language model limit is exhausted. Try again later.",
            )
        raw.isBlank() ->
            AppLanguage.t(
                "Не удалось выполнить действие. Повторите попытку.",
                "The action failed. Try again.",
            )
        else -> raw
    }
}

/** Human-readable mode/model/connection line; never exposes internal intent ids. */
fun llmSummary(status: JsonObject?): String {
    if (status == null) return AppLanguage.t("Состояние модели неизвестно", "Model state is unknown")
    val mode = status["modeLabel"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
        ?: "Интеллектуальный"
    val model = status["model"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()
    val state = status["state"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()
    val fallbackActive = status["fallbackActive"]?.let {
        runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull()
    } == true
    val stateText = when (state) {
        "available" -> AppLanguage.t("модель доступна", "model available")
        "unavailable" -> AppLanguage.t("модель недоступна", "model unavailable")
        "cooling" -> if (fallbackActive) {
            AppLanguage.t("пауза, отвечает резерв", "paused, fallback answers")
        } else {
            AppLanguage.t("пауза после отказа", "paused after a failure")
        }
        "not_configured" -> AppLanguage.t("модель не настроена", "model not configured")
        "quota_exceeded" -> AppLanguage.t("лимит исчерпан", "limit exhausted")
        "offline" -> AppLanguage.t("офлайн", "offline")
        "test" -> AppLanguage.t("тестовая модель", "test model")
        else -> AppLanguage.t("не проверена", "not tested")
    }
    return listOf(AppLanguage.translate(mode), model.takeIf { it.isNotBlank() }, stateText)
        .filterNotNull().joinToString(" • ")
}

/** Clearly marks a probe result as historical instead of presenting it as live. */
fun llmCheckedAt(status: JsonObject?): String {
    val ts = status?.get("checkedAt")?.let {
        runCatching { it.jsonPrimitive.longOrNull }.getOrNull()
    } ?: return AppLanguage.t("Проверка ещё не выполнялась", "No test has run yet")
    val age = System.currentTimeMillis() - ts
    val time = SimpleDateFormat("HH:mm", AppLanguage.locale()).format(Date(ts))
    return if (age <= 10L * 60 * 1000) {
        AppLanguage.t("Последняя проверка: $time", "Last check: $time")
    } else {
        AppLanguage.t("Последняя проверка: $time (устарела)", "Last check: $time (stale)")
    }
}
