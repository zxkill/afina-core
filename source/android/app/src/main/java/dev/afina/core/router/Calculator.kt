package dev.afina.core.router

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Safe arithmetic parser. No eval, no reflection, no code execution. The
 * grammar is small and fully bounded; unsupported input returns null.
 */
object Calculator {
    private const val MAX_EXPRESSION = 300
    private const val MAX_ABS_RESULT = 1e15

    fun eval(raw: String): Double? {
        if (raw.length > MAX_EXPRESSION) return null
        val normalized = normalize(raw)
        if (normalized.isBlank()) return null
        return try {
            val p = Parser(normalized)
            val v = p.expression()
            if (p.pos != normalized.length || !v.isFinite() || abs(v) > MAX_ABS_RESULT) null else v
        } catch (_: Throwable) { null }
    }

    fun normalize(raw: String): String {
        var s = raw.lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(',', '.')
            .replace(Regex("(?:^|\\s)и(?:\\s|$)"), "+")
        s = RussianNumberWords.replace(s)
        s = s.replace(" ", "")
        s = s.replace("сколько будет", "")
        s = s.replace("посчитай", "")
        s = s.replace("вычисли", "")
        s = s.replace("рассчитай", "")
        s = s.replace("сколько", "")
        s = s.replace("равно", "")
        s = s.replace("плюс", "+")
        s = s.replace("минус", "-")
        s = s.replace("умножитьна", "*")
        s = s.replace("умножить", "*")
        s = s.replace("разделитьна", "/")
        s = s.replace("разделить", "/")
        s = s.replace("делитьна", "/")
        s = s.replace("делить", "/")
        s = s.replace("открытьскобку", "(")
        s = s.replace("закрытьскобку", ")")
        s = s.replace("открытьскобка", "(")
        s = s.replace("закрытьскобка", ")")
        s = s.replace("вквадрате", "^2")
        s = s.replace("вкубе", "^3")
        s = s.replace("встепени", "^")
        s = s.replace("кореньиз", "sqrt")
        s = s.replace("квадратныйкореньиз", "sqrt")
        s = s.replace("процентовот", "%of")
        s = s.replace("процентаот", "%of")
        s = s.replace("процент", "%")
        s = s.replace("на", "*") // only safe after the explicit word replacements above
        s = s.replace("х", "*").replace("·", "*").replace("÷", "/")
        // Normalize a percentage-of expression before the parser sees it.
        s = Regex("(\\d+(?:\\.\\d+)?)%of(\\d+(?:\\.\\d+)?)").replace(s) { m ->
            val pct = m.groupValues[1].toDoubleOrNull() ?: return@replace m.value
            val base = m.groupValues[2].toDoubleOrNull() ?: return@replace m.value
            "($pct/100*$base)"
        }
        return s.filter { it.isDigit() || it in "+-*/%^().;abcdefghijklmnopqrstuvwxyz" }
    }

    fun format(value: Double): String {
        if (abs(value - value.toLong()) < 1e-9) return value.toLong().toString()
        val r = String.format(Locale.US, "%.6f", value).trimEnd('0').trimEnd('.')
        return r.replace('.', ',')
    }

    private class Parser(val s: String) {
        var pos = 0

        fun expression(): Double {
            var v = term()
            while (true) {
                when {
                    eat('+') -> v += term()
                    eat('-') -> v -= term()
                    else -> return v
                }
            }
        }

        fun term(): Double {
            var v = unary()
            while (true) {
                when {
                    eat('*') -> v *= unary()
                    eat('/') -> {
                        val d = unary()
                        if (abs(d) < 1e-15) error("division by zero")
                        v /= d
                    }
                    eat('%') -> {
                        val d = unary()
                        if (abs(d) < 1e-15) error("modulo by zero")
                        v %= d
                    }
                    else -> return v
                }
            }
        }

        fun unary(): Double {
            if (eat('+')) return unary()
            if (eat('-')) return -unary()
            return power()
        }

        fun power(): Double {
            var base = atom()
            if (eat('^')) {
                val exp = unary()
                if (abs(exp) > 100) error("exponent too large")
                base = base.pow(exp)
            }
            return base
        }

        fun atom(): Double {
            if (eat('(')) {
                val v = expression()
                if (!eat(')')) error("missing )")
                return v
            }
            if (s.startsWith("sqrt", pos)) { pos += 4; return sqrt(argument()) }
            if (s.startsWith("abs", pos)) { pos += 3; return kotlin.math.abs(argument()) }
            if (s.startsWith("sin", pos)) { pos += 3; return sin(argument()) }
            if (s.startsWith("cos", pos)) { pos += 3; return cos(argument()) }
            if (s.startsWith("tan", pos)) { pos += 3; return tan(argument()) }
            if (s.startsWith("round", pos)) { pos += 5; return round(argument()) }
            if (s.startsWith("floor", pos)) { pos += 5; return floor(argument()) }
            if (s.startsWith("ceil", pos)) { pos += 4; return ceil(argument()) }
            if (s.startsWith("max", pos)) { pos += 3; return minMax(true) }
            if (s.startsWith("min", pos)) { pos += 3; return minMax(false) }
            if (s.startsWith("pi", pos)) { pos += 2; return Math.PI }
            if (eat('e')) return Math.E
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
            if (start == pos) error("number expected")
            return s.substring(start, pos).toDouble()
        }

        fun argument(): Double {
            if (eat('(')) {
                val v = expression()
                if (!eat(')')) error("missing )")
                return v
            }
            // sqrt9 form
            return unary()
        }

        fun minMax(isMax: Boolean): Double {
            if (!eat('(')) error("( expected")
            var v = expression()
            var count = 1
            while (eat(';')) {
                val n = expression()
                v = if (isMax) max(v, n) else min(v, n)
                count++
            }
            if (!eat(')') || count < 1) error(") expected")
            return v
        }

        fun eat(c: Char): Boolean {
            if (pos < s.length && s[pos] == c) { pos++; return true }
            return false
        }
    }
}

object RussianNumberWords {
    private val units = mapOf(
        "ноль" to 0, "нуль" to 0, "один" to 1, "одна" to 1, "два" to 2, "две" to 2,
        "три" to 3, "четыре" to 4, "пять" to 5, "шесть" to 6, "семь" to 7,
        "восемь" to 8, "девять" to 9, "десять" to 10, "одиннадцать" to 11,
        "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14,
        "пятнадцать" to 15, "шестнадцать" to 16, "семнадцать" to 17,
        "восемнадцать" to 18, "девятнадцать" to 19,
    )
    private val tens = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50,
        "шестьдесят" to 60, "семьдесят" to 70, "восемьдесят" to 80, "девяносто" to 90,
    )
    private val hundreds = mapOf(
        "сто" to 100, "двести" to 200, "триста" to 300, "четыреста" to 400,
        "пятьсот" to 500, "шестьсот" to 600, "семьсот" to 700, "восемьсот" to 800,
        "девятьсот" to 900,
    )

    /** Replaces runs of Russian number words with digits; leaves other text alone. */
    fun replace(input: String): String {
        val words = input.split(Regex("[^a-zа-я0-9.]+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return input
        val out = StringBuilder()
        var i = 0
        while (i < input.length) {
            if (input[i].isLetter()) {
                var j = i
                while (j < input.length && input[j].isLetter()) j++
                val word = input.substring(i, j)
                val value = units[word] ?: tens[word] ?: hundreds[word]
                if (value != null) {
                    var total = value
                    var k = j
                    var consumed = false
                    while (true) {
                        var m = k
                        while (m < input.length && !input[m].isLetter() && input[m] != '+' && input[m] != '-' && input[m] != '*' && input[m] != '/') m++
                        var n = m
                        while (n < input.length && input[n].isLetter()) n++
                        val nextWord = if (n > m) input.substring(m, n) else ""
                        val next = units[nextWord] ?: tens[nextWord] ?: hundreds[nextWord]
                        if (next == null) break
                        total += next
                        k = n
                        consumed = true
                    }
                    out.append(total)
                    i = if (consumed) k else j
                } else {
                    out.append(word)
                    i = j
                }
            } else {
                out.append(input[i]); i++
            }
        }
        return out.toString()
    }
}
