package dev.afina.core.wake

/** A stop word found in a short answer-time utterance. */
data class StopMatch(val word: String, val prefixed: Boolean)

/**
 * Recognises a short hands-free stop command said over the answer.
 *
 * The stop word must sit at an edge of the utterance: "стоп", "и стоп",
 * "стоп, пожалуйста", "Афина, стоп". Words from the answer itself are allowed
 * next to it because the microphone also hears the speaker; a transcript that
 * consists only of words from the answer is treated as echo and rejected.
 * A normal command such as "Афина, останови таймер" is not a stop.
 */
object StopPhrase {
    private val PREFIXES = setOf("афина", "эй", "окей", "слушай")
    private val FILLERS = setOf(
        "пожалуйста", "афина", "эй", "окей", "слушай", "ну", "да", "и", "а", "вот",
    )
    private val WORDS = setOf(
        "стоп", "stop", "остановись", "останови", "остановите", "остановить",
        "хватит", "замолчи", "замолчите", "тихо", "прекрати", "прекратите",
        "отмена", "отмени", "отмените", "довольно",
    )

    fun match(transcript: String, answer: String = "", maxTokens: Int = 6): StopMatch? {
        val tokens = WakeMatcher.tokenize(transcript)
        if (tokens.isEmpty() || tokens.size > maxTokens) return null
        val answerTokens = WakeMatcher.tokenize(answer)
        if (isEcho(tokens, answerTokens)) return null
        var start = 0
        var prefixed = false
        while (start < tokens.size && isAny(tokens[start], PREFIXES)) {
            start++
            prefixed = true
        }
        val index = tokens.indices.firstOrNull { isAny(tokens[it], WORDS) } ?: return null
        if (index > 0 && tokens[index - 1] == "не") return null

        val edge = when {
            index == start && tokens.drop(index + 1).all { allowed(it, answerTokens) } -> true
            index == tokens.lastIndex && tokens.subList(start, index).all { allowed(it, answerTokens) } -> true
            else -> false
        }
        return if (edge) StopMatch(tokens[index], prefixed) else null
    }

    fun matches(transcript: String, answer: String = "", maxTokens: Int = 6): Boolean =
        match(transcript, answer, maxTokens) != null

    /**
     * True when every token of the candidate appears in the answer (or is a
     * filler). Such audio is the speaker's own TTS leaking into the microphone,
     * not a user command.
     */
    fun isEcho(transcript: String, answer: String): Boolean =
        isEcho(WakeMatcher.tokenize(transcript), WakeMatcher.tokenize(answer))

    private fun isEcho(tokens: List<String>, answerTokens: List<String>): Boolean {
        if (tokens.isEmpty() || answerTokens.isEmpty()) return false
        return tokens.all { token ->
            isAny(token, FILLERS) || answerTokens.any { near(token, it) }
        }
    }

    private fun allowed(token: String, answerTokens: List<String>): Boolean =
        isAny(token, FILLERS) || isAny(token, WORDS) || answerTokens.any { near(token, it) }

    private fun isAny(token: String, words: Set<String>): Boolean =
        words.any { near(token, it) }

    private fun near(a: String, b: String): Boolean =
        if (a.length < 3 || b.length < 3) a == b else WakeMatcher.distance(a, b) <= 1
}
