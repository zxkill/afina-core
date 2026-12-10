package dev.afina.core.tts.local.stress

/**
 * Rule switch for the ported RuVoice text layer. The default set matches the
 * RuVoice defaults: presentation/screen-reader features are off, speech rules
 * are on.
 */
class Rules(private val off: Set<String> = emptySet()) {
    fun on(key: String): Boolean = (key in off) == (key in DEFAULT_OFF)

    /** Focus mask strength for `*word*`; matches RuVoice's default. */
    val focusLevel: Int = 3

    companion object {
        const val LINK_WORD = "link_word"

        val DEFAULT_OFF = setOf(
            "symbol_names",
            "fast_start",
            "drop_links",
            "drop_emails",
            "drop_images",
            "en_proxy_books",
            "en_proxy_sr",
            "letter_echo_all",
            "letter_echo",
            "verbose_log",
            "sr_link_word",
            LINK_WORD,
            "screen_reader",
        )
    }
}
