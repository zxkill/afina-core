package dev.afina.core.skills

import dev.afina.core.model.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

class ReminderSkill : Skill {
    override val metadata = SkillMetadata(
        id = "reminder",
        name = "Напоминания",
        version = "1.0",
        description = "Локальные напоминания с сохранением в SQLite и уведомлением на телефоне.",
        examples = listOf("напомни через 10 минут купить хлеб", "какие у меня напоминания", "отмени напоминание про хлеб"),
        parameters = listOf(
            SkillParameter("action", "string", true, "add|list|cancel", listOf("add", "list", "cancel")),
            SkillParameter("text", "string", false, "Reminder text"),
            SkillParameter("dueAt", "string", false, "Epoch millis"),
            SkillParameter("query", "string", false, "Text to find for cancellation"),
        ),
        resultSchema = "text",
        permissions = listOf("memory.reminder.read", "memory.reminder.write"),
        risk = Risk.MEDIUM,
        timeoutMs = 3000,
    )

    override suspend fun execute(context: SkillContext): SkillOutcome {
        val action = context.params["action"] ?: "list"
        val userId = context.request.effectiveUserId
            ?: throw SkillDeniedException("reminders_require_user")
        val decision = context.permissions.check(
            context.request.principal,
            context.request.speakerIdentity?.status,
            if (action == "list") Operation.READ else Operation.WRITE,
            ResourceRef("reminder", ownerUserId = userId, risk = Risk.LOW),
        )
        if (!decision.allowed) {
            if (decision.requiresConfirmation && context.params["_confirmed"] != "true") {
                return SkillOutcome(
                    text = "",
                    needsConfirmation = true,
                    confirmationPrompt = when (action) {
                        "add" -> "Создать напоминание «${context.params["text"] ?: ""}»? Подтвердите на авторизованном клиенте."
                        "cancel" -> "Отменить напоминание? Подтвердите на авторизованном клиенте."
                        else -> "Показать личные напоминания? Подтвердите на авторизованном клиенте."
                    },
                )
            }
            if (!decision.requiresConfirmation) throw SkillDeniedException(decision.reason)
        }
        return when (action) {
            "add" -> add(context, userId)
            "list" -> list(context, userId)
            "cancel" -> cancel(context, userId)
            else -> throw SkillValidationException("unknown reminder action: $action")
        }
    }

    private fun add(context: SkillContext, userId: String): SkillOutcome {
        val text = context.params["text"]?.trim().orEmpty()
        if (text.isBlank()) return SkillOutcome("Что именно напомнить?")
        val dueAt = context.params["dueAt"]?.toLongOrNull()
            ?: return SkillOutcome("На какое время поставить напоминание? Скажите, например: «напомни через 10 минут проверить чай».")
        if (dueAt <= System.currentTimeMillis() + 1000) {
            return SkillOutcome("Время напоминания уже прошло. Ничего не создал.")
        }
        val payload = buildJsonObject {
            put("text", text)
            put("userId", userId)
            put("deviceId", context.request.deviceId)
            put("createdAt", System.currentTimeMillis())
        }.toString()
        val task = context.store.scheduleTask(userId, "reminder", payload, priority = 3,
            scheduledAt = dueAt, deadline = dueAt + 3600_000, maxAttempts = 3)
        context.scheduler?.wake()
        val whenText = formatDue(context, dueAt)
        return SkillOutcome(
            text = "Напоминание создано: $whenText — «$text».",
            data = buildJsonObject { put("taskId", task.taskId); put("dueAt", dueAt) },
        )
    }

    private fun list(context: SkillContext, userId: String): SkillOutcome {
        val tasks = context.store.listTasks(userId, "reminder").filter { it.status == "scheduled" || it.status == "running" }
        if (tasks.isEmpty()) return SkillOutcome("Активных напоминаний нет.")
        val lines = tasks.take(10).mapNotNull { task ->
            val text = payloadText(task.payload) ?: return@mapNotNull null
            "— ${formatDue(context, task.scheduledAt)}: $text"
        }
        return SkillOutcome("Напоминания:\n" + lines.joinToString("\n"))
    }

    private fun cancel(context: SkillContext, userId: String): SkillOutcome {
        val query = context.params["query"]?.trim().orEmpty()
        val tasks = context.store.listTasks(userId, "reminder")
            .filter { it.status == "scheduled" || it.status == "running" }
            .filter { query.isBlank() || (payloadText(it.payload) ?: "").contains(query, ignoreCase = true) }
        if (tasks.isEmpty()) return SkillOutcome("Не нашёл такое напоминание. Ничего не отменил.")
        if (tasks.size > 1 && query.isBlank()) {
            val names = tasks.take(5).mapNotNull { payloadText(it.payload) }
            return SkillOutcome("Уточните, какое напоминание отменить: " + names.joinToString(", ") + ".")
        }
        var removed = 0
        for (task in tasks) if (context.store.cancelTask(task.taskId, userId)) removed++
        return SkillOutcome(if (removed > 0) "Отменил напоминание." else "Не удалось отменить напоминание.")
    }

    private fun payloadText(payload: String): String? = try {
        Json.parseToJsonElement(payload).jsonObject["text"]?.jsonPrimitive?.content
    } catch (_: Throwable) { null }

    private fun formatDue(context: SkillContext, dueAt: Long): String {
        val zone = try { ZoneId.of(context.request.timezone) } catch (_: Throwable) { ZoneId.systemDefault() }
        val due = Instant.ofEpochMilli(dueAt).atZone(zone)
        val today = LocalDate.now(zone)
        val day = when (due.toLocalDate()) {
            today -> "сегодня"
            today.plusDays(1) -> "завтра"
            else -> due.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru", "RU")))
        }
        return "$day в ${due.format(DateTimeFormatter.ofPattern("HH:mm"))}"
    }
}
