package dev.afina.core.integrations

import dev.afina.core.model.Risk
import dev.afina.core.router.TimeFormatting
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.ZoneId
import java.time.ZonedDateTime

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
