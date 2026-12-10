package dev.afina.core.skills

import dev.afina.core.model.*
import dev.afina.core.router.Calculator

class CalculatorSkill : Skill {
    override val metadata = SkillMetadata(
        id = "calculator",
        name = "Калькулятор",
        version = "1.0",
        description = "Безопасный математический парсер без исполнения кода.",
        examples = listOf("сколько будет 2 плюс 2", "посчитай 15 процентов от 200"),
        parameters = listOf(SkillParameter("expression", "string", true, "Arithmetic expression")),
        resultSchema = "text",
        permissions = listOf("public"),
        risk = Risk.LOW,
    )

    override suspend fun execute(context: SkillContext): SkillOutcome {
        val expr = context.params["expression"] ?: context.request.content
        val value = Calculator.eval(expr)
            ?: return SkillOutcome("Не смог разобрать выражение. Поддерживаются числа, скобки, + − × ÷, степень, корень и проценты.")
        return SkillOutcome("Получается ${Calculator.format(value)}.")
    }
}

class SmallTalkSkill : Skill {
    override val metadata = SkillMetadata(
        id = "smalltalk",
        name = "Короткий ответ",
        version = "1.0",
        description = "Приветствие, благодарность и краткая справка о возможностях.",
        examples = listOf("привет", "что ты умеешь", "спасибо"),
        parameters = emptyList(),
        resultSchema = "text",
        permissions = listOf("public"),
        risk = Risk.LOW,
    )

    override suspend fun execute(context: SkillContext): SkillOutcome {
        val name = context.request.effectiveUserId
            ?.let { context.store.getUser(it)?.displayName }
            ?.takeIf { context.request.principal.role != Role.GUEST }
        val text = when (context.params["_intent"]) {
            "smalltalk.greeting" -> if (name != null) "Здравствуйте, $name. Чем помочь?" else "Здравствуйте. Чем помочь?"
            "smalltalk.thanks" -> "Пожалуйста."
            "smalltalk.wellbeing" -> "Работаю штатно. Готов помочь с временем, датой, калькулятором, списками покупок, напоминаниями и громкостью."
            "smalltalk.identity" -> "Я цифровое ядро вашего помощника. Работаю на Fold 5, личные данные храню локально и не передаю их без разрешения. Умею время, дату, калькулятор, списки покупок, напоминания, громкость и диагностику."
            "smalltalk.help" -> "Доступно: время и дата, время в другом городе, калькулятор, личный и семейный список покупок, напоминания, громкость устройства и диагностика для администратора."
            else -> "Готов помочь."
        }
        return SkillOutcome(text)
    }
}
