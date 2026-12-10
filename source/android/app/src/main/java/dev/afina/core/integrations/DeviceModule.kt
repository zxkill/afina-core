package dev.afina.core.integrations

import dev.afina.core.model.PermissionDecision
import dev.afina.core.storage.CoreStore
import dev.afina.core.transport.ClientToolHub
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Android device module. The manifest lives on the server so the LLM can see
 * the tools, but execution happens on the connected client through
 * ClientToolHub. The module is installed implicitly for every signed-in device.
 */
class DeviceModule(
    private val store: CoreStore,
    private val hub: ClientToolHub,
) : BuiltinModule {

    override val manifest = ModuleManifest(
        id = "android-device",
        name = "Этот телефон",
        version = "1.0.0",
        author = "Jarvis Core",
        description = "Будильники, таймеры, напоминания, календарь, громкость и фонарик на подключённом телефоне.",
        type = "device",
        category = "device",
        permissions = listOf("device.alarm", "device.volume", "device.calendar", "device.flashlight"),
        official = true,
        intents = mapOf(
            "alarm.set" to "alarm.set",
            "timer.set" to "timer.set",
            "reminder.set" to "reminder.set",
            "calendar.list" to "calendar.list",
            "calendar.create" to "calendar.create",
            "flashlight.set" to "flashlight.set",
        ),
        tools = listOf(
            ToolManifest(
                name = "alarm.set",
                description = "Поставить системный будильник на телефоне.",
                args = objectSchema(
                    mapOf(
                        "hour" to intProperty("Час 0–23"),
                        "minute" to intProperty("Минута 0–59"),
                        "label" to stringProperty("Подпись будильника"),
                        "skipUi" to booleanProperty("Не открывать приложение часов"),
                    ),
                    listOf("hour", "minute"),
                ),
                timeoutMs = 8000,
            ),
            ToolManifest(
                name = "timer.set",
                description = "Запустить системный таймер на телефоне.",
                args = objectSchema(
                    mapOf(
                        "seconds" to intProperty("Длительность в секундах"),
                        "label" to stringProperty("Подпись таймера"),
                        "skipUi" to booleanProperty("Не открывать приложение часов"),
                    ),
                    listOf("seconds"),
                ),
                timeoutMs = 8000,
            ),
            ToolManifest(
                name = "reminder.set",
                description = "Создать системное напоминание на телефоне; сработает после перезагрузки.",
                args = objectSchema(
                    mapOf(
                        "text" to stringProperty("Текст напоминания"),
                        "atEpochMs" to intProperty("Момент срабатывания, epoch ms"),
                    ),
                    listOf("text", "atEpochMs"),
                ),
                timeoutMs = 8000,
            ),
            ToolManifest(
                name = "calendar.list",
                description = "События календаря на телефоне за период.",
                args = objectSchema(
                    mapOf(
                        "fromEpochMs" to intProperty("Начало периода, epoch ms"),
                        "toEpochMs" to intProperty("Конец периода, epoch ms"),
                        "limit" to intProperty("Максимум событий, 1–50"),
                    ),
                ),
                timeoutMs = 8000,
            ),
            ToolManifest(
                name = "calendar.create",
                description = "Создать событие в календаре телефона.",
                args = objectSchema(
                    mapOf(
                        "title" to stringProperty("Название события"),
                        "startEpochMs" to intProperty("Начало, epoch ms"),
                        "endEpochMs" to intProperty("Конец, epoch ms"),
                        "location" to stringProperty("Место"),
                        "calendarId" to intProperty("ID календаря (необязательно)"),
                    ),
                    listOf("title", "startEpochMs", "endEpochMs"),
                ),
                timeoutMs = 8000,
            ),
            ToolManifest(
                name = "volume.set",
                description = "Изменить громкость медиа на телефоне.",
                args = objectSchema(
                    mapOf(
                        "level" to intProperty("Уровень 0–100"),
                        "delta" to intProperty("Относительное изменение −100…100"),
                    ),
                ),
                timeoutMs = 5000,
            ),
            ToolManifest(
                name = "flashlight.set",
                description = "Включить или выключить фонарик телефона.",
                args = objectSchema(mapOf("on" to booleanProperty("Включить")), listOf("on")),
                timeoutMs = 5000,
            ),
        ),
    )

    override suspend fun authorize(context: ToolCallContext, tool: ToolManifest): PermissionDecision? {
        val runtime = store.deviceRuntime(context.deviceId)
            ?: return PermissionDecision(false, false, "device_not_found")
        if (!supportsTool(runtime.capabilitiesJson, tool.name)) {
            return PermissionDecision(false, false, "device_tool_not_supported")
        }
        if (!hub.isOnline(context.deviceId)) {
            return PermissionDecision(false, false, "device_offline")
        }
        return PermissionDecision(true, false, "device_capability")
    }

    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
        val caller = context.clientTool
            ?: return ToolCallResult.failure(
                "not_connected",
                "Телефон не на связи. Действие доступно в приложении Companion.",
            )
        val timeout = (tool.timeoutMs ?: 8000)
        val response = caller(context.deviceId, tool.name, context.args, timeout)
            ?: return ToolCallResult.failure("timeout", "Телефон не ответил. Проверьте, что Companion открыт.")
        val ok = response["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        val payload = response["result"] as? JsonObject
        if (!ok) {
            val error = response["error"]?.jsonPrimitive?.contentOrNull
                ?: payload?.stringArg("error")
                ?: "module_error"
            val message = payload?.stringArg("message") ?: deviceErrorMessage(error)
            return ToolCallResult.failure(error, message)
        }
        val message = payload?.stringArg("message")
            ?: "Готово."
        return ToolCallResult(true, message, payload)
    }

    private fun supportsTool(capabilitiesJson: String?, tool: String): Boolean {
        if (capabilitiesJson.isNullOrBlank()) return false
        return try {
            val root = ModuleManifests.json.parseToJsonElement(capabilitiesJson).jsonObject
            (root["deviceTools"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.contains(tool) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun deviceErrorMessage(code: String): String = when (code) {
        "permission_required" -> "Чтобы выполнить действие, разрешите доступ в настройках Android."
        "exact_alarm_denied" -> "Разрешите точные будильники в настройках Android."
        "calendar_unavailable" -> "Календарь недоступен: нет календаря с правом записи."
        "flashlight_unavailable" -> "Фонарик недоступен на этом устройстве."
        "not_connected" -> "Телефон не на связи."
        "timeout", "tool_timeout" -> "Телефон не ответил."
        else -> "Не удалось выполнить действие: $code"
    }

    /** Manifest snippet used by the client when it reports capabilities. */
    fun capabilityToolNames(): List<String> = manifest.tools.map { it.name }

    companion object {
        fun capabilityPayload(tools: List<String>) = buildJsonObject {
            put("deviceTools", buildJsonArray { tools.forEach { add(JsonPrimitive(it)) } })
        }
    }
}

private fun objectSchema(properties: Map<String, JsonObject>, required: List<String> = emptyList()): JsonObject =
    buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { properties.forEach { (name, schema) -> put(name, schema) } })
        if (required.isNotEmpty()) {
            put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        }
    }

private fun stringProperty(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun intProperty(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

private fun booleanProperty(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}
