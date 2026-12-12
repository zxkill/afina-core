package dev.afina.core.wake

/**
 * Text normalisation and fuzzy phrase matching for the wake word.
 *
 * The phrase must start the utterance (optionally after "эй", "окей" or
 * "слушай"). Per-token Levenshtein distance 1 is allowed for tokens of at
 * least three characters, and voiced/voiceless pairs are treated as equal,
 * because ASR often hears "афина" as "авина" or "апина" in a noisy room.
 */
class WakeMatcher(private val phrasesProvider: () -> List<String>) {

    data class Match(
        val matched: Boolean,
        val phrase: String = "",
        val score: Float = 0f,
        val command: String = "",
        val consumedTokens: Int = 0,
    )

    /** A prefix can reject background speech, but must never become a truncated command. */
    internal suspend fun recognize(
        samples: FloatArray,
        triggerSamples: Int,
        threshold: Float,
        transcribe: suspend (FloatArray) -> String,
    ): Pair<String, Match> {
        if (samples.size > triggerSamples) {
            val prefix = transcribe(samples.copyOf(triggerSamples))
            val trigger = match(prefix, threshold)
            if (!trigger.matched) return prefix to trigger
        }
        val text = transcribe(samples)
        return text to match(text, threshold)
    }

    fun match(transcript: String, threshold: Float = 0.75f): Match {
        val tokens = tokenize(transcript)
        if (tokens.isEmpty()) return Match(false)
        val prefixes = setOf("эй", "окей", "слушай")
        val phrases = phrasesProvider()
            .map { tokenize(it) }
            .filter { it.isNotEmpty() }
            .sortedByDescending { it.size }

        for (phrase in phrases) {
            val starts = mutableListOf(0)
            if (tokens.firstOrNull() in prefixes && tokens.size > 1) starts += 1
            for (start in starts) {
                if (start + phrase.size > tokens.size) continue
                var score = 0f
                var ok = true
                for (i in phrase.indices) {
                    val distance = distance(phrase[i], tokens[start + i])
                    when {
                        distance == 0 -> score += 1f
                        distance == 1 && phrase[i].length >= 3 -> score += 0.7f
                        else -> { ok = false; break }
                    }
                }
                if (!ok) continue
                val normalized = score / phrase.size
                if (normalized < threshold) continue
                val consumed = start + phrase.size
                val command = tokens.drop(consumed).joinToString(" ")
                return Match(
                    matched = true,
                    phrase = phrase.joinToString(" "),
                    score = normalized,
                    command = command,
                    consumedTokens = consumed,
                )
            }
        }
        return Match(false)
    }

    companion object {
        private val PUNCTUATION = Regex("[^а-яa-z0-9\\s]")

        fun tokenize(text: String): List<String> {
            val normalized = text.lowercase()
                .replace('ё', 'е')
                .replace(PUNCTUATION, " ")
                .trim()
            if (normalized.isEmpty()) return emptyList()
            return normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
        }

        /** Collapse voiced/voiceless pairs and drop hard/soft signs. */
        fun canonical(token: String): String {
            val out = StringBuilder(token.length)
            for (ch in token) {
                when (ch) {
                    'б' -> out.append('п')
                    'в' -> out.append('ф')
                    'г' -> out.append('к')
                    'д' -> out.append('т')
                    'ж' -> out.append('ш')
                    'з' -> out.append('с')
                    'ъ', 'ь' -> Unit
                    else -> out.append(ch)
                }
            }
            return out.toString()
        }

        fun distance(a: String, b: String): Int {
            val x = canonical(a)
            val y = canonical(b)
            if (x == y) return 0
            if (x.isEmpty()) return y.length
            if (y.isEmpty()) return x.length
            var prev = IntArray(y.length + 1) { it }
            for (i in 1..x.length) {
                val cur = IntArray(y.length + 1)
                cur[0] = i
                for (j in 1..y.length) {
                    cur[j] = minOf(
                        prev[j] + 1,
                        cur[j - 1] + 1,
                        prev[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1,
                    )
                }
                prev = cur
            }
            return prev[y.length]
        }
    }
}
