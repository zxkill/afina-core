package dev.afina.core.llm

/**
 * Chooses a reasoning budget for one turn. The owner can force a level, but the
 * default "auto" keeps short commands cheap and reserves high effort for
 * research, tool work and genuinely complex requests.
 */
object ReasoningPolicy {
    fun normalizedMode(raw: String): String = when (raw.lowercase()) {
        "off", "none", "minimal" -> "off"
        "low" -> "low"
        "medium", "normal" -> "medium"
        "high" -> "high"
        "auto" -> "auto"
        else -> "auto"
    }

    fun choose(text: String, category: String, mode: String, configured: String): String {
        val forced = normalizedMode(mode)
        if (forced != "auto") return if (forced == "off") "" else forced
        val t = text.lowercase()
        // "agent" is the transport for every cloud turn, so it must not imply
        // high effort. Only genuine research wording (or the research category)
        // earns the expensive budget; ordinary chat stays at medium/low.
        val research = category == "research" ||
            Regex("(найди|поищи|в интернете|новост|источник|ссылк|сравни|исследуй|проанализируй|докажи|архитектур|спланируй)")
                .containsMatchIn(t)
        return when {
            research -> "high"
            t.length > 900 -> "high"
            t.length < 45 && Regex("(привет|здравствуй|спасибо|как дела|доброе утро|добрый вечер|пока)")
                .containsMatchIn(t) -> "low"
            t.length > 350 -> "medium"
            else -> "medium"
        }
    }

    fun label(effort: String): String = when (effort) {
        "high" -> "высокий"
        "medium" -> "средний"
        "low" -> "низкий"
        else -> "выключен"
    }
}
