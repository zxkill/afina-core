package dev.afina.core.wake

/**
 * Recognises a short hands-free stop command said over the answer.
 *
 * Only a whole short utterance matches: "стоп", "остановись", "Афина, стоп",
 * "стоп, пожалуйста". A longer phrase is rejected, so the tail of Afina's own
 * speech picked up by the microphone ("сейчас узнаю погоду") cannot stop her.
 * One-edit variants are accepted for long words because ASR often hears
 * "остановить" as "останови" and the wake name as "авина".
 */
object StopPhrase {
    private val PREFIXES = setOf("афина", "эй", "окей", "слушай")
    private val FILLERS = setOf("пожалуйста", "афина", "эй", "окей", "слушай", "ну", "да")
    private val WORDS = setOf(
        "стоп", "остановись", "останови", "остановите", "остановить",
        "хватит", "замолчи", "замолчите", "тихо", "прекрати", "прекратите",
        "отмена", "отмени", "отмените", "довольно",
    )

    fun matches(transcript: String, maxTokens: Int = 4): Boolean {
        val tokens = WakeMatcher.tokenize(transcript)
        if (tokens.isEmpty() || tokens.size > maxTokens) return false
        val words = tokens.dropWhile { isAny(it, PREFIXES) }
        if (words.isEmpty() || words.size > 3) return false
        var stopSeen = false
        for (token in words) {
            when {
                isAny(token, WORDS) -> stopSeen = true
                isAny(token, FILLERS) -> Unit
                else -> return false
            }
        }
        return stopSeen
    }

    private fun isAny(token: String, words: Set<String>): Boolean =
        words.any { near(token, it) }

    private fun near(a: String, b: String): Boolean =
        if (a.length < 3 || b.length < 3) a == b else WakeMatcher.distance(a, b) <= 1
}
