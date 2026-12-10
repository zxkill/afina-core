package dev.afina.core.memory

/**
 * Local pre-flight classification and redaction for text that would leave the
 * device. This is a conservative filter, not a proof of anonymity: it removes
 * obvious credentials and keeps known-sensitive categories local.
 *
 * The filter is intentionally shared by the dialog path, the LLM memory
 * extractor, background jobs and the agentic runtime so no path silently
 * bypasses cloud-transfer policy.
 */
object MemoryPrivacyFilter {
    private val secretPatterns = listOf(
        Regex("(?iu)(api[_-]?key|access[_-]?token|refresh[_-]?token|password|passwd|secret|bearer)\\s*[:=]?\\s*\\S+"),
        Regex("(?iu)(пароль|токен|api[_-]?ключ|секрет|код доступа)\\s*[:=]?\\s*\\S+"),
        Regex("(?iu)\\b(sk|oc_sk|ghp|xox[baprs])[-_][A-Za-z0-9_-]{12,}"),
        Regex("(?iu)\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    )
    private val health = Regex("(?iu)(аллерг|диагноз|болезн|лечен|таблет|health|medical|allerg|diagnos)")
    private val financial = Regex("(?iu)(карт[аы]|счёт|счет|iban|банк|зарплат|доход|налог|кредит|bank|salary|income|tax)")
    private val address = Regex("(?iu)(адрес|улиц|проспект|квартир|дом \\d|address|street|apartment)")
    // Short identifiers must be whole words: "инн" occurs inside "длинный",
    // which must not turn an ordinary question into a document refusal.
    private val thirdParty = Regex(
        "(?iu)(паспорт|снилс|инн\\s*\\d{10,12}|номер телефона|телефон \\+|passport|social security|phone \\+)",
    )

    fun sensitivityOf(text: String): MemorySensitivity = when {
        secretPatterns.any { it.containsMatchIn(text) } -> MemorySensitivity.SECRET
        health.containsMatchIn(text) -> MemorySensitivity.HEALTH
        financial.containsMatchIn(text) -> MemorySensitivity.FINANCIAL
        thirdParty.containsMatchIn(text) -> MemorySensitivity.DOCUMENT
        address.containsMatchIn(text) -> MemorySensitivity.ADDRESS
        else -> MemorySensitivity.NORMAL
    }

    fun safeForCloud(text: String): Boolean = sensitivityOf(text) == MemorySensitivity.NORMAL

    /** Redacts obvious credentials and long tokens; keeps ordinary prose. */
    fun redact(text: String): String {
        var out = text
        for (r in secretPatterns) out = r.replace(out, "[REDACTED]")
        return out.take(16_000)
    }

    /**
     * A model candidate is accepted as USER_STATED only when the source text
     * contains enough of the proposed content. This prevents a model from
     * inventing a fact and storing it as a user statement.
     */
    fun supportedBySource(content: String, source: String): Boolean {
        val c = tokens(content)
        if (c.isEmpty()) return false
        val s = tokens(source).map { stem(it) }.toSet()
        if (s.isEmpty()) return false
        val hit = c.count { stem(it) in s }
        val required = maxOf(1, kotlin.math.ceil(c.size * 0.6).toInt())
        return hit >= required ||
            normalize(source).contains(normalize(content).take(80)) && content.length >= 12
    }

    /** A short prefix approximates Russian inflection without a dictionary. */
    private fun stem(token: String): String = when {
        token.length >= 5 -> token.take(3)
        token.length == 4 -> token.take(4)
        else -> token
    }

    fun normalize(s: String): String =
        s.lowercase().replace('ё', 'е').replace(Regex("[^а-яa-z0-9]+"), " ").trim()

    private fun tokens(s: String): Set<String> =
        Regex("[а-яёa-z0-9]{3,}").findAll(normalize(s)).map { it.value }.toSet()
}
