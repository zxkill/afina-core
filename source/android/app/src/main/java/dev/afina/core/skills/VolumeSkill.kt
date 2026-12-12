package dev.afina.core.skills

import dev.afina.core.model.*
import dev.afina.core.tools.ToolContext

class VolumeSkill : Skill {
    override val metadata = SkillMetadata(
        id = "volume",
        name = "Громкость устройства",
        version = "1.0",
        description = "Управляет громкостью конкретного разрешённого устройства через инструмент ядра.",
        examples = listOf("сделай громче", "громкость 40", "выключи звук на телефоне"),
        parameters = listOf(
            SkillParameter("action", "string", true, "up|down|set|mute|max|get"),
            SkillParameter("level", "integer", false, "0..100"),
            SkillParameter("target", "string", false, "request|phone|computer|tablet"),
        ),
        resultSchema = "text",
        permissions = listOf("device.volume.execute"),
        risk = Risk.LOW,
        tools = listOf("device.volume"),
        timeoutMs = 4000,
    )

    override suspend fun execute(context: SkillContext): SkillOutcome {
        val action = context.params["action"] ?: "get"
        val hint = context.params["target"] ?: "request"
        val target = context.deviceActions.resolveTarget(context.request, hint, context.store)
            ?: return SkillOutcome(
                if (hint == "request") "Не удалось определить устройство."
                else "Не нашёл одно разрешённое устройство «$hint». Уточните, на каком устройстве изменить громкость."
            )
        if (action == "get") {
            val value = if (target.deviceId == context.request.deviceId) {
                context.store.getSetting("volume:${target.deviceId}")
            } else null
            return SkillOutcome(
                if (value != null) "Последняя известная громкость устройства «${target.name}»: $value%."
                else "Текущую громкость удалённого устройства можно посмотреть на самом клиенте. Я не буду угадывать значение."
            )
        }

        val (toolParams, text) = when (action) {
            "set" -> {
                val level = context.params["level"]?.toIntOrNull()?.coerceIn(0, 100)
                    ?: return SkillOutcome("Не понял уровень громкости. Скажите число от 0 до 100.")
                mapOf("level" to level.toString()) to "Устанавливаю громкость $level% на устройстве «${target.name}»."
            }
            "up" -> mapOf("delta" to "10") to "Делаю громче на устройстве «${target.name}»."
            "down" -> mapOf("delta" to "-10") to "Делаю тише на устройстве «${target.name}»."
            "mute" -> mapOf("level" to "0") to "Выключаю звук на устройстве «${target.name}»."
            "max" -> mapOf("level" to "100") to "Ставлю максимальную громкость на устройстве «${target.name}»."
            else -> return SkillOutcome("Не понял команду громкости.")
        }
        val result = context.tools.execute("device.volume", ToolContext(
            request = context.request,
            params = toolParams + ("targetDeviceId" to target.deviceId),
            store = context.store,
            permissions = context.permissions,
            actions = context.deviceActions,
            confirmed = context.confirmed,
        ))
        val executed = result.executed?.let { listOf(it) } ?: emptyList()
        val response = when {
            result.success -> text
            result.detail == "device_not_connected" ->
                "Устройство «${target.name}» не подключено. Громкость не изменена."
            result.detail == "client_acknowledged" ->
                "Клиент «${target.name}» подтвердил изменение громкости."
            result.detail?.startsWith("denied") == true ->
                "Недостаточно прав для управления громкостью этого устройства."
            else -> "Не удалось изменить громкость: ${result.detail}."
        }
        return SkillOutcome(response, executedActions = executed)
    }
}
