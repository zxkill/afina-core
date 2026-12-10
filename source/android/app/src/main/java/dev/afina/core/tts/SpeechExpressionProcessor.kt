package dev.afina.core.tts

/**
 * Local, punctuation-driven expression layer. It never changes the chat text
 * and never calls a cloud model. Engines that do not support an expression are
 * given plain text instead of invented parameters.
 */
object SpeechExpressionProcessor {
    fun apply(text: String, caps: SpeechCapabilities?): String {
        var s = text
        if (caps?.expressive == true) {
            // Markdown strong emphasis becomes Silero/RuVoice logical stress.
            s = s.replace(Regex("\\*\\*([^*]+)\\*\\*"), "*$1*")
        } else {
            s = s.replace("*", "")
        }
        if (caps?.pauses == true && caps.nativeNormalization) {
            // Paragraph breaks become an explicit pause for engines that expose
            // the {pause:ms} extension; otherwise punctuation remains.
            s = s.replace(Regex("\\s*\\n\\s*\\n\\s*"), " {pause:260} ")
        }
        return s.trim()
    }
}

/**
 * Bounded queue used by the streaming adapter. The existing StreamingTts
 * remains the orchestrator; this class makes the cancellation/backpressure
 * contract explicit and testable.
 */
class SpeechQueue(private val capacity: Int = 16) {
    private val items = ArrayDeque<SpeechRequest>()
    @Volatile private var cancelled = false

    @Synchronized
    fun offer(item: SpeechRequest): Boolean {
        if (cancelled || items.size >= capacity) return false
        items.addLast(item)
        return true
    }

    @Synchronized
    fun take(): SpeechRequest? {
        if (cancelled) return null
        return items.removeFirstOrNull()
    }

    @Synchronized
    fun cancel() {
        cancelled = true
        items.clear()
    }

    @Synchronized
    fun size(): Int = items.size
}
