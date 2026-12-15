package dev.afina.core.llm

/**
 * Chooses a reasoning budget for one turn. The owner can force a level, but the
 * default "auto" keeps short commands and tool actions unthinked and reserves
 * reasoning for explanation, research and genuinely complex requests.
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
        if (forced != "auto") return if (forced == "off") "off" else forced
        val t = text.lowercase()
        // "agent" is the transport for every cloud turn, so it must not imply
        // high effort. Only genuine research wording (or the research category)
        // earns the expensive budget; ordinary commands stay without thinking
        // and knowledge questions get a moderate budget.
        val research = category == "research" ||
            Regex("(найди|поищи|в интернете|новост|источник|ссылк|сравни|исследуй|проанализируй|докажи|архитектур|спланируй)")
                .containsMatchIn(t)
        val explanation = Regex(
            "(почему|зачем|объясни|расскажи|сравни|проанализируй|докажи|кто такой|кто такая|кто такие|" +
                "что такое|как работает|как устроен|как устроена|в чем разница|в чём разница)"
        ).containsMatchIn(t)
        return when {
            research -> "high"
            t.length > 900 -> "high"
            explanation -> "medium"
            t.length > 350 -> "medium"
            else -> "off"
        }
    }

    /**
     * Maps the logical budget to the provider request. For deepseek-family
     * gateways omitting reasoning_effort still leaves thinking on; `none`
     * explicitly disables it. Other providers may reject an unknown effort,
     * so for them "off" keeps the old behavior (omit the field).
     */
    fun requestEffort(vendor: String, model: String, effort: String): String? {
        val value = effort.trim()
        if (value.isBlank()) return null
        val normalized = value.lowercase()
        if (normalized == "none" || normalized == "off" || normalized == "minimal") {
            val deepseek = vendor.lowercase() in setOf("opencode_go", "opencode", "deepseek") ||
                model.startsWith("deepseek", ignoreCase = true)
            return if (deepseek) "none" else null
        }
        return value
    }

    fun label(effort: String): String = when (effort) {
        "high" -> "высокий"
        "medium" -> "средний"
        "low" -> "низкий"
        else -> "выключен"
    }
}
