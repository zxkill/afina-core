package dev.afina.core.integrations

import dev.afina.core.memory.CloudTransferPolicy
import dev.afina.core.memory.MemoryCandidate
import dev.afina.core.memory.MemoryManager
import dev.afina.core.memory.MemoryOrigin
import dev.afina.core.memory.MemoryPrivacyFilter
import dev.afina.core.memory.MemoryRepository
import dev.afina.core.memory.MemoryRetrieval
import dev.afina.core.memory.MemorySensitivity
import dev.afina.core.model.Operation
import dev.afina.core.model.PermissionDecision
import dev.afina.core.model.ResourceRef
import dev.afina.core.model.Risk
import dev.afina.core.router.TimeFormatting
import dev.afina.core.security.PermissionManager
import dev.afina.core.skills.WeatherSkill
import dev.afina.core.storage.CoreStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

fun JsonObject.stringArg(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: (this[name] as? JsonPrimitive)?.content

fun JsonObject.intArg(name: String): Int? =
    (this[name] as? JsonPrimitive)?.content?.toIntOrNull()

private fun stringProperty(description: String, enum: List<String> = emptyList()): JsonObject =
    buildJsonObject {
        put("type", "string")
        put("description", description)
        if (enum.isNotEmpty()) put("enum", buildJsonArray { enum.forEach { add(JsonPrimitive(it)) } })
    }

private fun objectSchema(
    properties: Map<String, JsonObject>,
    required: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject { properties.forEach { (name, schema) -> put(name, schema) } })
    if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
}

/** Time and date. Same wording as the pre-module TimeSkill. */
class TimeModule(private val now: () -> ZonedDateTime = { ZonedDateTime.now() }) : BuiltinModule {

    override val manifest = ModuleManifest(
        id = "time",
        name = "Время и дата",
        version = "1.0.0",
        author = "Jarvis Core",
        description = "Текущее время, дата, день недели и время в другом городе.",
        type = "builtin",
        category = "time",
        permissions = listOf("public"),
        official = true,
        intents = mapOf(
            "time.now" to "get_time",
            "time.city" to "get_time",
            "date.today" to "get_date",
            "date.weekday" to "get_date",
        ),
        tools = listOf(
            ToolManifest(
                name = "get_time",
                description = "Текущее время. Можно указать IANA timezone или город для ответа.",
                args = objectSchema(
                    mapOf(
                        "timezone" to stringProperty("IANA zone, e.g. Europe/Moscow"),
                        "city" to stringProperty("Город, как его назвать в ответе"),
                    ),
                ),
                timeoutMs = 2000,
            ),
            ToolManifest(
                name = "get_date",
                description = "Текущая дата, день недели и часовой пояс.",
                args = objectSchema(mapOf("timezone" to stringProperty("IANA zone, e.g. Europe/Moscow"))),
                timeoutMs = 2000,
            ),
        ),
    )

    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
        val zone = zoneOf(context)
        val at = now().withZoneSameInstant(zone)
        return when (tool.name) {
            "get_time" -> {
                val city = context.args.stringArg("city")?.trim()
                val text = if (context.intent == "time.city" || !city.isNullOrBlank()) {
                    val label = (city ?: zone.id.substringAfterLast('/').replace('_', ' '))
                        .replaceFirstChar { it.titlecase() }
                    "В $label сейчас ${TimeFormatting.time(at)} (${zone.id})."
                } else {
                    "Сейчас ${TimeFormatting.time(at)}."
                }
                ToolCallResult(true, text, buildJsonObject {
                    put("time", TimeFormatting.time(at))
                    put("timezone", zone.id)
                    put("epochMs", at.toInstant().toEpochMilli())
                })
            }
            "get_date" -> {
                val text = if (context.intent == "date.weekday") {
                    "Сегодня ${TimeFormatting.weekday(at)}, ${TimeFormatting.date(at)}."
                } else {
                    "Сегодня ${TimeFormatting.date(at)}."
                }
                ToolCallResult(true, text, buildJsonObject {
                    put("date", at.toLocalDate().toString())
                    put("weekday", TimeFormatting.weekday(at))
                    put("timezone", zone.id)
                })
            }
            else -> ToolCallResult.failure("unknown_tool", "Неизвестный инструмент времени.")
        }
    }

    private fun zoneOf(context: ToolCallContext): ZoneId {
        val raw = context.args.stringArg("timezone")
            ?: context.args.stringArg("zone")
            ?: context.request?.timezone
        return try {
            if (raw.isNullOrBlank()) ZoneId.systemDefault() else ZoneId.of(raw)
        } catch (_: Throwable) {
            ZoneId.systemDefault()
        }
    }
}

/** Weather via the existing Open-Meteo provider, exposed as a module tool. */
class WeatherModule(private val weather: WeatherSkill) : BuiltinModule {

    override val manifest = ModuleManifest(
        id = "weather",
        name = "Погода",
        version = "1.0.0",
        author = "Jarvis Core",
        description = "Текущая погода и прогноз на день через Open-Meteo.",
        type = "builtin",
        category = "weather",
        permissions = listOf("public"),
        official = true,
        intents = mapOf("weather.now" to "weather_now"),
        tools = listOf(
            ToolManifest(
                name = "weather_now",
                description = "Текущая погода в городе: температура, ветер, осадки.",
                args = objectSchema(
                    mapOf("city" to stringProperty("Город; по умолчанию Магнитогорск")),
                ),
                timeoutMs = 9000,
            ),
        ),
        health = HealthSpec(path = "/health", timeoutMs = 3000),
    )

    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
        if (tool.name != "weather_now") {
            return ToolCallResult.failure("unknown_tool", "Неизвестный инструмент погоды.")
        }
        val requested = context.args.stringArg("city")?.trim().orEmpty()
        val city = requested.ifBlank { "Магнитогорск" }
        return try {
            val snapshot = weather.snapshot(city)
            ToolCallResult(
                true,
                snapshot.text,
                buildJsonObject {
                    put("city", snapshot.city)
                    put("source", "open-meteo")
                    put("temperature", snapshot.temperature)
                    put("feelsLike", snapshot.feelsLike)
                    put("minToday", snapshot.minToday)
                    put("maxToday", snapshot.maxToday)
                    put("precipitationChance", snapshot.precipitationChance)
                    put("updatedAt", snapshot.updatedAt)
                    put("latitude", snapshot.latitude)
                    put("longitude", snapshot.longitude)
                },
            )
        } catch (e: Throwable) {
            ToolCallResult.failure(
                "module_error",
                "Не удалось получить погоду для «$city». Проверьте интернет на телефоне и попробуйте ещё раз.",
            )
        }
    }

    override suspend fun health(): ToolCallResult = try {
        weather.snapshot("Магнитогорск")
        ToolCallResult(true, "Open-Meteo доступен")
    } catch (e: Throwable) {
        ToolCallResult(false, "Open-Meteo недоступен: ${(e.message ?: e.javaClass.simpleName).take(120)}", errorCode = "module_error")
    }
}

/**
 * Personal memory. The module owns memory policy; the core only routes a call
 * and validates arguments. Extraction stays asynchronous and is not exposed as
 * a tool.
 */
class MemoryModule(
    private val store: CoreStore,
    private val repository: MemoryRepository,
    private val manager: MemoryManager,
    private val retrieval: MemoryRetrieval,
    private val permissionManager: PermissionManager,
) : BuiltinModule {

    override val manifest = ModuleManifest(
        id = "memory",
        name = "Память",
        version = "1.0.0",
        author = "Jarvis Core",
        description = "Личные факты, профиль, проекты, поиск и удаление с подтверждением.",
        type = "builtin",
        category = "memory",
        permissions = listOf("memory.personal.read", "memory.personal.write", "memory.personal.delete"),
        official = true,
        intents = mapOf(
            "memory.remember" to "memory_remember",
            "memory.forget" to "memory_forget",
            "memory.profile" to "memory_profile",
            "memory.project" to "memory_project",
            "memory.why" to "memory_why",
            "memory.optout" to "memory_optout",
            "memory.correct" to "memory_correct",
        ),
        tools = listOf(
            ToolManifest(
                name = "memory_search",
                description = "Поиск только в личной памяти текущего пользователя. Возвращает фрагменты с источником.",
                args = objectSchema(
                    mapOf(
                        "query" to stringProperty("Поисковый запрос"),
                        "limit" to buildJsonObject {
                            put("type", "integer")
                            put("minimum", 1)
                            put("maximum", 10)
                        },
                    ),
                    required = listOf("query"),
                ),
                timeoutMs = 5000,
            ),
            ToolManifest(
                name = "memory_write",
                description = "Предложить факт в память на проверку. Не пишет запись напрямую.",
                args = objectSchema(
                    mapOf(
                        "content" to stringProperty("Факт о текущем пользователе"),
                        "type" to stringProperty("Тип факта", listOf("fact", "preference", "project", "goal")),
                    ),
                    required = listOf("content"),
                ),
                timeoutMs = 5000,
                permissions = listOf("memory.personal.write"),
            ),
            ToolManifest(
                name = "memory_remember",
                description = "Сохранить факт в личную память пользователя.",
                args = objectSchema(mapOf("content" to stringProperty("Что запомнить")), listOf("content")),
                confirmation = "sensitive",
                timeoutMs = 5000,
            ),
            ToolManifest(
                name = "memory_forget",
                description = "Удалить подходящую запись из личной памяти.",
                args = objectSchema(mapOf("content" to stringProperty("Что забыть")), listOf("content")),
                confirmation = "sensitive",
                timeoutMs = 5000,
                permissions = listOf("memory.personal.delete"),
            ),
            ToolManifest(
                name = "memory_profile",
                description = "Что ассистент знает о текущем пользователе.",
                timeoutMs = 3000,
            ),
            ToolManifest(
                name = "memory_project",
                description = "Активные проекты пользователя из памяти.",
                timeoutMs = 3000,
            ),
            ToolManifest(
                name = "memory_why",
                description = "Откуда взята информация: ближайшие записи и источники.",
                args = objectSchema(mapOf("query" to stringProperty("Вопрос или утверждение"))),
                timeoutMs = 4000,
            ),
            ToolManifest(
                name = "memory_optout",
                description = "Не использовать текущий разговор для долговременной памяти.",
                timeoutMs = 2000,
            ),
            ToolManifest(
                name = "memory_correct",
                description = "Подсказка, как исправить запись в памяти.",
                timeoutMs = 2000,
            ),
        ),
    )

    override suspend fun authorize(context: ToolCallContext, tool: ToolManifest): PermissionDecision? {
        val userId = context.userId ?: return PermissionDecision(false, false, "user_required")
        val action = when (tool.name) {
            "memory_search", "memory_profile", "memory_project", "memory_why" -> Operation.READ
            "memory_forget" -> Operation.DELETE
            else -> Operation.WRITE
        }
        val risk = if (tool.name == "memory_forget") Risk.HIGH else Risk.LOW
        return permissionManager.check(
            context.principal,
            context.request?.speakerIdentity?.status,
            action,
            ResourceRef("personal_memory", ownerUserId = userId, risk = risk),
        )
    }

    override fun confirmationPrompt(context: ToolCallContext, tool: ToolManifest): String =
        when (tool.name) {
            "memory_forget" -> "Удалить воспоминание${context.args.stringArg("content")?.let { " «${it.take(80)}»" } ?: ""}? Подтвердите на авторизованном клиенте."
            "memory_remember" -> "Сохранить «${context.args.stringArg("content")?.take(120) ?: "факт"}» в личную память? Подтвердите на авторизованном клиенте."
            else -> "Голосовая операция с личной памятью требует подтверждения на авторизованном клиенте."
        }

    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
        val userId = context.userId ?: return ToolCallResult.failure("permission_denied", "Сначала войдите в аккаунт.")
        return when (tool.name) {
            "memory_search" -> search(context, userId)
            "memory_write" -> write(context, userId)
            "memory_remember" -> remember(context, userId)
            "memory_forget" -> forget(context, userId)
            "memory_profile" -> profile(userId)
            "memory_project" -> projects(userId)
            "memory_why" -> why(context, userId)
            "memory_optout" -> optout(context)
            "memory_correct" -> ToolCallResult(
                true,
                "Скажите исправление в форме «Запомни, что …» или удалите запись в разделе «Память».",
            )
            else -> ToolCallResult.failure("unknown_tool", "Неизвестный инструмент памяти.")
        }
    }

    private suspend fun search(context: ToolCallContext, userId: String): ToolCallResult {
        val query = context.args.stringArg("query")?.trim().orEmpty()
        if (query.isBlank()) return ToolCallResult.failure("invalid_args", "Что найти в памяти?")
        val limit = (context.args.intArg("limit") ?: 5).coerceIn(1, 10)
        val results = retrieval.search(userId, query, "personal", limit, includeFamily = false)
        val visible = if (context.cloudTarget) {
            results.filter {
                CloudTransferPolicy.canSend(repository, userId, it.item) &&
                    MemoryPrivacyFilter.safeForCloud(it.item.content)
            }
        } else {
            results
        }
        if (visible.isEmpty()) return ToolCallResult(true, "no_relevant_memories")
        return ToolCallResult(true, visible.joinToString("\n") { r ->
            "- ${r.item.content.take(220)} (source=${r.item.sourceId ?: "unknown"}, score=${"%.3f".format(r.score)})"
        })
    }

    private fun write(context: ToolCallContext, userId: String): ToolCallResult {
        val content = context.args.stringArg("content")?.trim().orEmpty()
        if (content.length < 3) return ToolCallResult.failure("invalid_args", "content_required")
        val type = context.args.stringArg("type")?.takeIf { it in setOf("fact", "preference", "project", "goal") } ?: "fact"
        val key = "agent:" + MemoryPrivacyFilter.normalize(content).replace(Regex("\\s+"), "-").take(80)
        val candidate = MemoryCandidate(
            id = "cand_tool_" + UUID.randomUUID().toString().take(10), space = "personal", ownerUserId = userId,
            type = type, recordKey = key, content = content.take(300), structured = null,
            confidence = 0.5f, salience = 0.4f, sensitivity = MemorySensitivity.NORMAL,
            origin = MemoryOrigin.ASSISTANT_INFERENCE, sourceId = "tool:memory_write", createdAt = System.currentTimeMillis(),
        )
        val id = repository.addCandidate(candidate)
        return ToolCallResult(true, "candidate_queued:$id")
    }

    private suspend fun remember(context: ToolCallContext, userId: String): ToolCallResult {
        val content = context.args.stringArg("content")?.trim().orEmpty()
        if (content.length < 3) return ToolCallResult(true, "Что именно запомнить?")
        val key = "manual:" + content.lowercase().replace('ё', 'е')
            .replace(Regex("[^а-яa-z0-9]+"), "-").trim('-').take(80)
        val applied = manager.apply(userId, MemoryCandidate(
            id = "cand_" + store.random(12), space = "personal", ownerUserId = userId,
            type = "fact", recordKey = key, content = content, structured = null,
            confidence = 1.0f, salience = 0.8f, sensitivity = MemorySensitivity.NORMAL,
            origin = MemoryOrigin.USER_STATED, sourceId = "src_manual", createdAt = System.currentTimeMillis(),
        ))
        applied.recordId?.let { id -> repository.getItem(id)?.let { retrieval.index(it) } }
        return ToolCallResult(true, "Запомнил: $content")
    }

    private suspend fun forget(context: ToolCallContext, userId: String): ToolCallResult {
        val content = context.args.stringArg("content")?.trim().orEmpty()
        if (content.length < 2) return ToolCallResult(true, "Что именно забыть?")
        val hits = retrieval.search(userId, content, "personal", 5, includeFamily = false)
        if (hits.isEmpty()) return ToolCallResult(true, "Не нашёл такую запись. Ничего не удалил.")
        if (hits.size > 1 && hits[0].score - hits[1].score < 0.15) {
            return ToolCallResult(
                true,
                "Нашёл несколько записей: " + hits.take(3).joinToString("; ") { it.item.content.take(80) } + ". Уточните.",
            )
        }
        val item = hits.first().item
        if (item.ownerUserId != userId) return ToolCallResult(true, "Запись принадлежит другому пространству. Ничего не удалил.")
        return if (repository.deleteCascade(item.id, userId)) {
            ToolCallResult(true, "Забыл: ${item.content.take(120)}")
        } else {
            ToolCallResult(true, "Не удалось удалить запись.")
        }
    }

    private fun profile(userId: String): ToolCallResult {
        val attrs = repository.listAttributes(userId)
        if (attrs.isEmpty()) return ToolCallResult(true, "Я пока не накопил структурированных сведений о вас.")
        return ToolCallResult(true, "Что я знаю о вас:\n" + attrs.take(20).joinToString("\n") { "— ${it.value}" })
    }

    private fun projects(userId: String): ToolCallResult {
        val projects = repository.listProjects(userId)
        if (projects.isEmpty()) return ToolCallResult(true, "Активных проектов в памяти нет.")
        return ToolCallResult(true, "Проекты:\n" + projects.take(8).joinToString("\n") {
            "— ${it.name}: ${it.goal.ifBlank { it.description }}"
        })
    }

    private suspend fun why(context: ToolCallContext, userId: String): ToolCallResult {
        val query = context.args.stringArg("query")?.trim().orEmpty()
            .ifBlank { context.request?.content.orEmpty() }
        val hits = retrieval.search(userId, query, "personal", 3, false)
        if (hits.isEmpty()) return ToolCallResult(true, "Не могу назвать конкретный источник: подходящей записи нет.")
        return ToolCallResult(true, "Ближайшие записи и источники:\n" + hits.joinToString("\n") {
            "— ${it.item.content.take(100)} (источник: ${it.item.sourceId ?: "нет"}, ${java.time.Instant.ofEpochMilli(it.item.updatedAt)})"
        })
    }

    private fun optout(context: ToolCallContext): ToolCallResult {
        context.sessionId?.let { store.setSetting("memory_optout:$it", "1") }
        return ToolCallResult(true, "Хорошо, этот разговор не будет использован для извлечения долговременной памяти.")
    }
}
