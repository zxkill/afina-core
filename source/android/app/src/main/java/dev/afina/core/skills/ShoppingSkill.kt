package dev.afina.core.skills

import dev.afina.core.model.*
import dev.afina.core.storage.ShoppingItem

class ShoppingSkill : Skill {
    override val metadata = SkillMetadata(
        id = "shopping",
        name = "Списки покупок",
        version = "1.0",
        description = "Личный и семейный списки покупок: добавление, просмотр, отметка, удаление и очистка.",
        examples = listOf(
            "добавь молоко в список покупок",
            "что в семейном списке покупок",
            "отметь хлеб купленным",
            "удали молоко из списка покупок",
        ),
        parameters = listOf(
            SkillParameter("action", "string", true, "add|list|check|uncheck|delete|clear",
                listOf("add", "list", "check", "uncheck", "delete", "clear")),
            SkillParameter("scope", "string", false, "personal|family|auto", listOf("personal", "family", "auto")),
            SkillParameter("item", "string", false, "Item name"),
            SkillParameter("quantity", "string", false, "Optional quantity"),
        ),
        resultSchema = "text",
        permissions = listOf("memory.shopping.read", "memory.shopping.write"),
        risk = Risk.MEDIUM,
        timeoutMs = 3000,
    )

    override suspend fun execute(context: SkillContext): SkillOutcome {
        val action = context.params["action"] ?: "list"
        val scope = resolveScope(context)
        val op = when (action) {
            "list" -> Operation.READ
            "add", "check", "uncheck" -> Operation.WRITE
            "delete", "clear" -> Operation.DELETE
            else -> Operation.READ
        }
        val risk = if (action == "clear") Risk.MEDIUM else Risk.LOW
        val owner = if (scope == "personal") context.request.effectiveUserId else null
        val resourceType = if (scope == "personal") "shopping_personal" else "shopping_family"
        val decision = context.permissions.check(
            context.request.principal,
            context.request.speakerIdentity?.status,
            op,
            ResourceRef(resourceType, ownerUserId = owner, risk = risk),
        )
        if (!decision.allowed) {
            if (decision.requiresConfirmation && context.params["_confirmed"] != "true") {
                return SkillOutcome(
                    text = "",
                    needsConfirmation = true,
                    confirmationPrompt = confirmationPrompt(context, action, scope),
                )
            }
            if (!decision.requiresConfirmation) throw SkillDeniedException(decision.reason)
        }

        return when (action) {
            "add" -> add(context, scope, owner)
            "list" -> list(context, scope, owner)
            "check", "uncheck" -> check(context, scope, owner, action == "check")
            "delete" -> delete(context, scope, owner)
            "clear" -> clear(context, scope, owner)
            else -> throw SkillValidationException("unknown shopping action: $action")
        }
    }

    private fun resolveScope(context: SkillContext): String {
        val raw = context.params["scope"] ?: "auto"
        return when (raw) {
            "personal", "family" -> raw
            else -> if (context.request.effectiveUserId != null) "personal" else "family"
        }
    }

    private fun add(context: SkillContext, scope: String, owner: String?): SkillOutcome {
        val item = context.params["item"]?.trim()?.trim('"', '«', '»', '.', ',', '!')
            ?.takeIf { it.isNotBlank() }
            ?: throw SkillValidationException("Не понял, что добавить в список покупок.")
        val quantity = context.params["quantity"]?.takeIf { it.isNotBlank() }
        val saved = context.store.addShoppingItem(scope, owner, item, quantity)
        val where = if (scope == "family") "семейный" else "личный"
        return SkillOutcome("Добавил «${saved.name}» в $where список покупок.")
    }

    private fun list(context: SkillContext, scope: String, owner: String?): SkillOutcome {
        val items = context.store.listShopping(scope, owner)
        val where = if (scope == "family") "Семейный" else "Личный"
        if (items.isEmpty()) return SkillOutcome("$where список покупок пуст.")
        val text = items.joinToString(", ") { item ->
            if (item.quantity.isNullOrBlank()) item.name else "${item.name} (${item.quantity})"
        }
        return SkillOutcome("$where список покупок: $text.")
    }

    private fun check(context: SkillContext, scope: String, owner: String?, done: Boolean): SkillOutcome {
        val item = context.params["item"]?.trim()?.trim('"', '«', '»', '.', ',', '!')
            ?.takeIf { it.isNotBlank() }
            ?: throw SkillValidationException("Не понял, какой товар отметить.")
        val ok = context.store.markShoppingItem(scope, owner, item, done)
        if (!ok) return SkillOutcome("В списке нет «$item». Ничего не изменил.")
        return SkillOutcome(if (done) "Отметил «$item» как купленное." else "Вернул «$item» в список.")
    }

    private fun delete(context: SkillContext, scope: String, owner: String?): SkillOutcome {
        val item = context.params["item"]?.trim()?.trim('"', '«', '»', '.', ',', '!')
            ?.takeIf { it.isNotBlank() }
            ?: throw SkillValidationException("Не понял, какой товар удалить.")
        val ok = context.store.deleteShoppingItem(scope, owner, item)
        if (!ok) return SkillOutcome("В списке нет «$item». Ничего не удалил.")
        return SkillOutcome("Удалил «$item» из списка покупок.")
    }

    private fun clear(context: SkillContext, scope: String, owner: String?): SkillOutcome {
        val count = context.store.clearShopping(scope, owner)
        val where = if (scope == "family") "семейный" else "личный"
        return SkillOutcome(if (count == 0) "$where список уже пуст." else "Очистил $where список покупок ($count поз.).")
    }

    private fun confirmationPrompt(context: SkillContext, action: String, scope: String): String {
        val where = if (scope == "family") "семейный" else "личный"
        val item = context.params["item"]?.let { " «$it»" } ?: ""
        val what = when (action) {
            "add" -> "Добавить$item в $where список покупок?"
            "check" -> "Отметить$item как купленное в $where списке?"
            "uncheck" -> "Вернуть$item в $where список?"
            "delete" -> "Удалить$item из $where списка?"
            "clear" -> "Очистить $where список покупок?"
            else -> "Показать $where список покупок?"
        }
        return "$what Подтвердите действие на авторизованном клиенте."
    }
}
