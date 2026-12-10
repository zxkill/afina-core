package dev.afina.core.skills

import dev.afina.core.model.*
import kotlinx.serialization.json.*

class DiagnosticsSkill : Skill {
    override val metadata = SkillMetadata(
        id = "diagnostics",
        name = "Диагностика",
        version = "1.0",
        description = "Состояние помощника, память, температура, очереди и речевые модели. Только администратор.",
        examples = listOf("диагностика", "сколько памяти", "температура телефона"),
        parameters = emptyList(),
        resultSchema = "json+text",
        permissions = listOf("admin.diagnostics"),
        risk = Risk.MEDIUM,
    )

    override suspend fun execute(context: SkillContext): SkillOutcome {
        val decision = context.permissions.check(
            context.request.principal,
            context.request.speakerIdentity?.status,
            Operation.READ,
            ResourceRef("diagnostics", risk = Risk.MEDIUM),
        )
        if (!decision.allowed) {
            if (decision.requiresConfirmation) throw SkillDeniedException("step_up_required")
            throw SkillDeniedException(decision.reason)
        }
        val data = context.diagnostics?.invoke() ?: mapOf("error" to "diagnostics_unavailable")
        val intent = context.params["_intent"] ?: "diagnostics.status"
        val text = when (intent) {
            "diagnostics.memory" -> {
                val used = data["processRamMb"] ?: data["ramUsedMb"] ?: "?"
                val total = data["ramTotalMb"] ?: "?"
                "Память процесса: $used МБ. Системная память: $used из $total МБ."
            }
            "diagnostics.thermal" -> {
                val temp = data["batteryTempC"] ?: "?"
                val thermal = data["thermalStatus"] ?: "?"
                "Температура батареи: $temp °C. Тепловой статус: $thermal."
            }
            else -> {
                val sb = StringBuilder("Диагностика: ")
                val pairs = listOf(
                    "uptimeS" to "uptime",
                    "processRamMb" to "RAM процесса",
                    "ramUsedMb" to "RAM занято",
                    "ramTotalMb" to "RAM всего",
                    "batteryTempC" to "температура",
                    "thermalStatus" to "thermal",
                    "ttsLoaded" to "TTS",
                    "asrLoaded" to "ASR",
                    "speakerLoaded" to "speaker",
                    "queueDepth" to "очередь",
                    "llmCalls30d" to "LLM за 30 дней",
                )
                sb.append(pairs.mapNotNull { (k, label) ->
                    data[k]?.let { "$label=$it" }
                }.joinToString(", "))
                sb.append('.')
                sb.toString()
            }
        }
        return SkillOutcome(text, data = toJson(data))
    }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject {
            for ((k, v) in value) put(k.toString(), toJson(v))
        }
        is Iterable<*> -> buildJsonArray { for (v in value) add(toJson(v)) }
        else -> JsonPrimitive(value.toString())
    }
}
