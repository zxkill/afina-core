package dev.afina.core.skills

import dev.afina.core.model.*
import dev.afina.core.personality.PersonalityAddress
import dev.afina.core.personality.PersonalityProfile
import dev.afina.core.personality.PersonalityTone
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
        val profile = context.store.loadPersonalityProfile()
        val text = text(context.params["_intent"], name, profile)
        return SkillOutcome(text)
    }

    companion object {
        fun text(
            intent: String?,
            name: String?,
            profile: PersonalityProfile = PersonalityProfile(),
        ): String {
            val informal = profile.address == PersonalityAddress.INFORMAL
            val friendly = profile.tone == PersonalityTone.FRIENDLY
            return when (intent) {
                "smalltalk.greeting" -> when {
                    informal && friendly ->
                        if (name != null) "Привет, $name! Как ты?" else "Привет! Как ты?"
                    informal && !friendly ->
                        if (name != null) "Здравствуй, $name. Чем помочь?" else "Здравствуй. Чем помочь?"
                    !informal && friendly ->
                        if (name != null) "Здравствуйте, $name! Как вы?" else "Здравствуйте! Как вы?"
                    else ->
                        if (name != null) "Здравствуйте, $name. Чем помочь?" else "Здравствуйте. Чем помочь?"
                }
                "smalltalk.thanks" -> if (friendly) "Пожалуйста! Рада помочь." else "Пожалуйста."
                "smalltalk.wellbeing" -> when {
                    friendly && informal -> "У меня всё хорошо, спасибо! А как ты?"
                    friendly -> "У меня всё хорошо, спасибо! А как вы?"
                    else -> "У меня всё в порядке. Чем помочь?"
                }
                "smalltalk.identity" ->
                    "Я Афина, персональная цифровая помощница. Помогаю с повседневными делами: временем, напоминаниями, списками и установленными модулями. " +
                        if (informal) "Скажи, что нужно." else "Скажите, что нужно."
                "smalltalk.help" ->
                    "Могу подсказать время и дату, посчитать, поставить напоминание и помочь с установленными модулями. " +
                        if (informal) "Скажи, что нужно." else "Скажите, что нужно."
                else -> "Рада помочь."
            }
        }
    }
}
