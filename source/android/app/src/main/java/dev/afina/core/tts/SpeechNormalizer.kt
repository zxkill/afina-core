package dev.afina.core.tts

import dev.afina.core.speech.SpeechTextNormalizer

/**
 * Text-to-speech preparation. The chat transcript is never modified; this
 * function is applied only to the text sent to the engine.
 *
 * Markdown is removed first, then the owner's pronunciation dictionary is
 * applied. Configuration switches only affect the synthesis copy, never the
 * stored message or the text shown on screen.
 */
object SpeechNormalizer {
    private const val PARAGRAPH = '\u0001'
    private const val EMPHASIS_OPEN = '\u0002'
    private const val EMPHASIS_CLOSE = '\u0003'

    fun prepare(raw: String, caps: TtsCapabilities?, config: TtsConfig): String {
        // Protect paragraph boundaries and Markdown emphasis before the general
        // normalizer collapses whitespace and strips presentation characters.
        var protected = raw.replace(Regex("\\n\\s*\\n"), PARAGRAPH.toString())
        if (caps?.expressive == true && config.expressive) {
            protected = protected.replace(
                Regex("\\*\\*([^*\\n]{1,120})\\*\\*"),
                "$EMPHASIS_OPEN$1$EMPHASIS_CLOSE",
            )
        }
        var text = SpeechTextNormalizer.normalize(protected)
        // Remove any leftover presentation-only markup.
        text = text.replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
        text = text.replace(Regex("https?://\\S+"), "ссылка")
        text = text.replace(Regex("[*_#>|]+"), " ")
        text = text.replace(Regex("\\s+"), " ").trim()
        if (text.isBlank()) return text

        // Pronunciation dictionary: whole words first, longest keys first.
        for ((from, to) in config.dictionary.entries.sortedByDescending { it.key.length }) {
            if (from.isBlank()) continue
            val pattern = Regex("(?iu)(?<![\\p{L}\\p{N}_])" + Regex.escape(from) + "(?![\\p{L}\\p{N}_])")
            text = pattern.replace(text, Regex.escapeReplacement(to))
        }

        if (caps?.pauses == true && config.pauses) {
            text = text.replace(PARAGRAPH.toString(), " {pause:260} ")
        } else {
            text = text.replace(PARAGRAPH.toString(), " ")
        }
        if (caps?.expressive == true && config.expressive) {
            text = text.replace(EMPHASIS_OPEN.toString(), "*")
                .replace(EMPHASIS_CLOSE.toString(), "*")
        } else {
            text = text.replace(EMPHASIS_OPEN.toString(), "")
                .replace(EMPHASIS_CLOSE.toString(), "")
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }
}
