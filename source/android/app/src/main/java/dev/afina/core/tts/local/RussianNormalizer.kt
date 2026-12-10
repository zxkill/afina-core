package dev.afina.core.tts.local

import java.util.Locale

/**
 * Pragmatic Russian normalizer for the Silero-local PoC. It covers the shapes
 * produced by our assistant (time, temperature, percent, simple units) and
 * leaves the full RuVoice Normalizer for the next stage.
 */
object RussianNormalizer {
    private val onesM = arrayOf(
        "ноль", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять",
        "десять", "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
        "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать",
    )
    private val onesF = arrayOf(
        "ноль", "одна", "две", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять",
        "десять", "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
        "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать",
    )
    private val tens = arrayOf(
        "", "", "двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят", "семьдесят",
        "восемьдесят", "девяносто",
    )
    private val hundreds = arrayOf(
        "", "сто", "двести", "триста", "четыреста", "пятьсот", "шестьсот", "семьсот",
        "восемьсот", "девятьсот",
    )
    private val months = arrayOf(
        "января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа",
        "сентября", "октября", "ноября", "декабря",
    )

    private val scaleForms = listOf(
        Triple("тысяча", "тысячи", "тысяч") to true,
        Triple("миллион", "миллиона", "миллионов") to false,
        Triple("миллиард", "миллиарда", "миллиардов") to false,
        Triple("триллион", "триллиона", "триллионов") to false,
    )

    fun normalize(input: String): String {
        var s = input
            .replace('\u2212', '-')
            .replace('\u2013', '-')
            .replace('\u2014', '-')
            .replace('\u00A0', ' ')
            .replace(Regex("[`*_#>|]+"), " ")
            .replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
            .replace(Regex("https?://\\S+"), "ссылка")
            .replace(Regex("\\s+"), " ")
        s = collapseThousands(s)
        s = normalizeTimes(s)
        s = normalizeTemperatures(s)
        s = normalizePercents(s)
        s = normalizeUnits(s)
        s = normalizeCurrency(s)
        s = normalizeDates(s)
        s = normalizeRemainingNumbers(s)
        s = s.replace(Regex("[A-Za-z]+")) { transliterate(it.value) }
        s = s
            .replace("т.д.", "так далее")
            .replace("т.е.", "то есть")
            .replace("т.к.", "так как")
            .replace("др.", "другое")
            .replace("ул.", "улица")
            .replace("рис.", "рисунок")
            .replace("стр.", "страница")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    fun normalizeTimes(text: String): String {
        return Regex("\\b(\\d{1,2}):(\\d{2})\\b").replace(text) { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val min = m.groupValues[2].toIntOrNull() ?: return@replace m.value
            if (h !in 0..23 || min !in 0..59) return@replace m.value
            val hw = numberToWords(h.toLong()) + " " + plural(h.toLong(), "час", "часа", "часов")
            if (min == 0) hw else "$hw " + numberToWords(min.toLong()) + " " +
                plural(min.toLong(), "минута", "минуты", "минут")
        }
    }

    private fun normalizeTemperatures(text: String): String {
        return Regex("([-]?\\d{1,3})\\s*(?:°C|°|градус(?:ов|а)?)").replace(text) { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            val abs = kotlin.math.abs(n)
            val word = numberToWords(abs) + " " + plural(abs, "градус", "градуса", "градусов")
            if (n < 0) "минус $word" else word
        }
    }

    private fun normalizePercents(text: String): String {
        return Regex("([-]?\\d+(?:[.,]\\d+)?)\\s*%").replace(text) { m ->
            val raw = m.groupValues[1].replace(',', '.')
            val n = raw.toDoubleOrNull() ?: return@replace m.value
            val abs = kotlin.math.abs(n)
            val whole = abs.toLong()
            val word = decimalWords(abs) + " " + plural(whole, "процент", "процента", "процентов")
            if (n < 0) "минус $word" else word
        }
    }

    private fun normalizeUnits(text: String): String {
        var s = text
        s = Regex("(\\d+(?:[.,]\\d+)?)\\s*м/с").replace(s) { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@replace m.value
            val whole = kotlin.math.abs(n).toLong()
            decimalWords(kotlin.math.abs(n)) + " " + plural(whole, "метр", "метра", "метров") + " в секунду"
        }
        s = Regex("(\\d+(?:[.,]\\d+)?)\\s*км/ч").replace(s) { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@replace m.value
            val whole = kotlin.math.abs(n).toLong()
            decimalWords(kotlin.math.abs(n)) + " " + plural(whole, "километр", "километра", "километров") + " в час"
        }
        s = Regex("(\\d+(?:[.,]\\d+)?)\\s*кг").replace(s) { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@replace m.value
            val whole = kotlin.math.abs(n).toLong()
            decimalWords(kotlin.math.abs(n)) + " " + plural(whole, "килограмм", "килограмма", "килограммов")
        }
        s = Regex("(\\d+(?:[.,]\\d+)?)\\s*км").replace(s) { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@replace m.value
            val whole = kotlin.math.abs(n).toLong()
            decimalWords(kotlin.math.abs(n)) + " " + plural(whole, "километр", "километра", "километров")
        }
        return s
    }

    fun normalizeMoney(input: String): String {
        val markers = listOf("₽", "$", "€", "руб", "доллар", "евро")
        if (markers.none { input.contains(it, ignoreCase = true) }) return input
        return normalizeCurrency(collapseThousands(input))
    }

    private fun collapseThousands(text: String): String =
        Regex("(?<![\\d.,])(\\d{1,3}(?: \\d{3})+)(?![\\d])").replace(text) {
            it.groupValues[1].replace(" ", "")
        }

    private fun normalizeCurrency(text: String): String {
        var s = Regex("([-]?\\d+(?:[.,]\\d+)?)\\s*(?:₽|руб(?:\\.|лей|ля|ль)?)").replace(text) { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@replace m.value
            money(n, "рубль", "рубля", "рублей", "копейка", "копейки", "копеек")
        }
        s = Regex("\\$\\s*([-]?\\d+(?:[.,]\\d+)?)").replace(s) { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@replace m.value
            money(n, "доллар", "доллара", "долларов", "цент", "цента", "центов")
        }
        s = Regex("([-]?\\d+(?:[.,]\\d+)?)\\s*€").replace(s) { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@replace m.value
            money(n, "евро", "евро", "евро", "цент", "цента", "центов")
        }
        return s
    }

    private fun money(
        value: Double,
        one: String,
        few: String,
        many: String,
        subOne: String,
        subFew: String,
        subMany: String,
    ): String {
        val totalSub = kotlin.math.round(kotlin.math.abs(value) * 100).toLong()
        val whole = totalSub / 100
        val sub = totalSub % 100
        val head = numberToWords(whole) + " " + plural(whole, one, few, many)
        val tail = if (sub > 0) {
            " " + numberToWords(sub) + " " + plural(sub, subOne, subFew, subMany)
        } else {
            ""
        }
        return (if (value < 0) "минус " else "") + head + tail
    }

    private fun normalizeDates(text: String): String {
        return Regex("\\b(\\d{1,2})\\.(\\d{1,2})\\.(\\d{2,4})\\b").replace(text) { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val month = m.groupValues[2].toIntOrNull() ?: return@replace m.value
            if (month !in 1..12) return@replace m.value
            val year = m.groupValues[3].toIntOrNull() ?: return@replace m.value
            "${numberToWords(day.toLong())} ${months[month - 1]} ${numberToWords(year.toLong())} года"
        }
    }

    private fun normalizeRemainingNumbers(text: String): String {
        return Regex("([-]?\\d+(?:[.,]\\d+)?)").replace(text) { m ->
            val raw = m.groupValues[1].replace(',', '.')
            val n = raw.toDoubleOrNull() ?: return@replace m.value
            val abs = kotlin.math.abs(n)
            val word = decimalWords(abs)
            if (n < 0) "минус $word" else word
        }
    }

    private fun decimalWords(value: Double): String {
        val whole = value.toLong()
        val frac = String.format(Locale.US, "%.6f", value).substringAfter('.').trimEnd('0')
        val base = numberToWords(whole)
        if (frac.isEmpty()) return base
        return "$base запятая " + frac.map { numberToWords(it.digitToInt().toLong()) }.joinToString(" ")
    }

    private fun numberToWords(n: Long): String {
        if (n == 0L) return "ноль"
        if (n < 0) return "минус " + numberToWords(-n)
        val parts = mutableListOf<String>()
        var rest = n
        val groups = mutableListOf<Long>()
        while (rest > 0) {
            groups += rest % 1000
            rest /= 1000
        }
        for (i in groups.indices.reversed()) {
            val q = groups[i]
            if (q == 0L) continue
            val feminine = i == 1
            parts += below1000(q.toInt(), feminine)
            if (i > 0) {
                val forms = scaleForms.getOrNull(i - 1) ?: continue
                parts += plural(q, forms.first.first, forms.first.second, forms.first.third)
            }
        }
        return parts.joinToString(" ")
    }

    private fun below1000(n: Int, feminine: Boolean): String {
        val parts = mutableListOf<String>()
        if (n / 100 > 0) parts += hundreds[n / 100]
        val rest = n % 100
        if (rest in 1..19) {
            parts += if (feminine) onesF[rest] else onesM[rest]
        } else if (rest >= 20) {
            parts += tens[rest / 10]
            val u = rest % 10
            if (u > 0) parts += if (feminine) onesF[u] else onesM[u]
        }
        return parts.joinToString(" ")
    }

    private fun plural(n: Long, one: String, few: String, many: String): String {
        val r10 = n % 10
        val r100 = n % 100
        return when {
            r100 in 11..19 -> many
            r10 == 1L -> one
            r10 in 2..4 -> few
            else -> many
        }
    }

    private fun transliterate(word: String): String {
        val map = mapOf(
            'a' to "а", 'b' to "б", 'c' to "к", 'd' to "д", 'e' to "е", 'f' to "ф",
            'g' to "г", 'h' to "х", 'i' to "и", 'j' to "дж", 'k' to "к", 'l' to "л",
            'm' to "м", 'n' to "н", 'o' to "о", 'p' to "п", 'q' to "к", 'r' to "р",
            's' to "с", 't' to "т", 'u' to "у", 'v' to "в", 'w' to "в", 'x' to "кс",
            'y' to "и", 'z' to "з",
        )
        val out = StringBuilder()
        for (c in word.lowercase()) out.append(map[c] ?: c)
        return out.toString()
    }
}
