package dev.afina.core.integrations

import dev.afina.core.model.Risk
import dev.afina.core.model.Skill
import dev.afina.core.model.SkillContext
import dev.afina.core.model.SkillMetadata
import dev.afina.core.model.SkillOutcome
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Routes a locally matched intent (time.now, weather.now, memory.forget ...) to
 * the module that owns it. No behavior lives here: the module resolves the tool
 * and produces the text.
 */
class ModuleSkill(
    private val module: RegisteredModule,
    private val runtime: ToolRuntime,
) : Skill {

    override val metadata = SkillMetadata(
        id = module.manifest.id,
        name = module.manifest.name,
        version = module.manifest.version,
        description = module.manifest.description,
        examples = emptyList(),
        parameters = emptyList(),
        resultSchema = "text",
        permissions = module.manifest.permissions,
        risk = module.tools.maxOfOrNull { it.risk } ?: Risk.LOW,
        tools = emptyList(),
        timeoutMs = (module.tools.maxOfOrNull { it.timeoutMs } ?: 5000).coerceIn(1000, 30_000),
    )

    override suspend fun execute(context: SkillContext): SkillOutcome {
        val intent = context.params["_intent"].orEmpty()
        val toolName = module.manifest.intents[intent]
            ?: module.tools.singleOrNull()?.tool?.name
            ?: module.tools.firstOrNull()?.tool?.name
            ?: return SkillOutcome("Инструмент недоступен.")
        val descriptor = runtime.descriptor("${module.manifest.id}:$toolName")
            ?: return SkillOutcome("Инструмент недоступен.")
        val args = buildJsonObject {
            for ((key, value) in context.params) {
                if (key.startsWith("_")) continue
                put(key, JsonPrimitive(value))
            }
        }
        val result = runtime.execute(
            principal = context.request.principal,
            toolId = descriptor.id,
            args = args,
            requestId = context.request.requestId,
            request = context.request,
            sessionId = context.request.sessionId,
            intent = intent,
            confirmed = context.confirmed,
            cloudTarget = false,
            clientTool = context.clientTool,
        )
        if (result.needsConfirmation) {
            return SkillOutcome(
                text = result.text.ifBlank { "Подтвердите действие на экране." },
                displayText = result.displayText,
                needsConfirmation = true,
                modelText = result.modelText,
                confirmationPrompt = result.confirmationPrompt ?: "Подтвердите действие на авторизованном клиенте.",
            )
        }
        if (!result.ok) {
            return SkillOutcome(errorText(result), displayText = result.displayText, data = result.data)
        }
        return SkillOutcome(result.text, displayText = result.displayText, data = result.data, modelText = result.modelText)
    }

    private fun errorText(result: ToolCallResult): String = when (result.errorCode) {
        "permission_denied" -> "Недостаточно прав для этого действия."
        "not_configured" -> "Инструмент не настроен. Откройте «Инструменты» и заполните настройки."
        "unauthorized" -> "Нужна авторизация в модуле. Откройте «Инструменты»."
        "timeout" -> "Инструмент не ответил вовремя. Попробуйте ещё раз."
        "rate_limited" -> "Слишком много запросов. Подождите минуту."
        "invalid_args" -> "Не понял параметры запроса. Уточните."
        else -> result.text.ifBlank { "Инструмент вернул ошибку." }
    }
}
