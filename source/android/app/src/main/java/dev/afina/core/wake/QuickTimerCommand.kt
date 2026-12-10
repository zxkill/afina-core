package dev.afina.core.wake

import kotlin.math.max

/**
 * Parses the stage-A timer command only. Stage B replaces this with the full
 * server scheduler; this parser exists so the dashboard can show a countdown
 * without a client.
 */
object QuickTimerCommand {
    data class Parsed(val seconds: Int, val label: String)

    private val numberWords = mapOf(
        "одну" to 1L, "один" to 1L, "одна" to 1L,
        "две" to 2L, "два" to 2L, "три" to 3L, "четыре" to 4L,
        "пять" to 5L, "шесть" to 6L, "семь" to 7L, "восемь" to 8L,
        "девять" to 9L, "десять" to 10L, "пятнадцать" to 15L,
        "двадцать" to 20L, "тридцать" to 30L, "сорок" to 40L,
        "пятьдесят" to 50L, "шестьдесят" to 60L,
    )

    private val unit = Regex(
        "(?:на\\s+)?(\\d{1,3}|одну|один|одна|две|два|три|четыре|пять|шесть|семь|восемь|девять|десять|пятнадцать|двадцать|тридцать|сорок|пятьдесят|шестьдесят)?\\s*(секунд\\w*|мин\\w*|час\\w*)",
        RegexOption.IGNORE_CASE,
    )

    fun parse(text: String): Parsed? {
        val lower = text.lowercase()
        if (!lower.contains("таймер")) return null
        val match = unit.find(lower) ?: return null
        val rawNumber = match.groupValues.getOrNull(1).orEmpty().trim()
        val rawUnit = match.groupValues.getOrNull(2).orEmpty()
        val n = when {
            rawNumber.isBlank() -> 1L
            rawNumber.all { it.isDigit() } -> rawNumber.toLongOrNull() ?: return null
            else -> numberWords[rawNumber] ?: return null
        }
        val seconds = when {
            rawUnit.startsWith("сек") -> n
            rawUnit.startsWith("мин") -> n * 60
            rawUnit.startsWith("час") -> n * 3600
            else -> return null
        }.coerceIn(1L, 86_400L)
        val label = Regex("(?:подписью|названием|для)\\s+(.+)", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.trim()
            ?.take(60)
            ?.takeIf { it.isNotBlank() }
            ?: "Таймер"
        return Parsed(seconds.toInt(), label)
    }

    fun human(seconds: Int): String {
        val m = max(0, seconds) / 60
        val s = max(0, seconds) % 60
        return when {
            m > 0 && s > 0 -> "$m мин $s с"
            m > 0 -> "$m мин"
            else -> "$s с"
        }
    }
}
