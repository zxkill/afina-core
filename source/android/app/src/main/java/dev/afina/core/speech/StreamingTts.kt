package dev.afina.core.speech

import android.util.Log
import dev.afina.core.observability.MetricsRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Turns a streaming answer into a queue of complete Russian sentences and
 * synthesizes them while the model is still producing text. This is sentence
 * streaming, not full-duplex audio; it deliberately waits for a semantic
 * boundary so the first audible fragment is not a chopped word.
 */
class StreamingTts(
    private val speech: SpeechService,
    private val metrics: MetricsRegistry,
    private val onAudio: suspend (ByteArray, String) -> Unit,
    private val onError: ((String) -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val buffer = StringBuilder()
    private var firstTextAt = 0L
    private var firstAudioAt = 0L
    private var chunks = 0
    private var sentences = 0
    private var lastEmitted = ""
    private var firstPartQueued = false

    private val worker: Job = scope.launch {
        for (sentence in queue) {
            if (sentence.isBlank()) continue
            try {
                val t0 = System.nanoTime()
                val wav = speech.synthesize(sentence)
                val audioMs = runCatching {
                    val info = dev.afina.core.WavReader.read(wav)
                    info.samples.size * 1000.0 / info.sampleRate
                }.getOrDefault(0.0)
                val synthMs = (System.nanoTime() - t0) / 1_000_000
                Log.i("StreamingTts", "chunk chars=${sentence.length} synthMs=$synthMs audioMs=${audioMs.toInt()} rtf=${String.format(java.util.Locale.US, "%.2f", if (audioMs > 0) synthMs / audioMs else 0.0)}")
                if (firstAudioAt == 0L) {
                    firstAudioAt = System.nanoTime()
                    metrics.observe("voice.first_audio_ms",
                        (firstAudioAt - (if (firstTextAt == 0L) firstAudioAt else firstTextAt)) / 1e6)
                }
                chunks++
                sentences++
                metrics.observe("tts.chunk_ms", (System.nanoTime() - t0) / 1e6)
                onAudio(wav, sentence)
            } catch (e: Throwable) {
                metrics.inc("tts.chunk_errors")
                onError?.invoke((e.message ?: e.javaClass.simpleName).take(160))
            }
        }
    }

    fun feed(delta: String) {
        if (delta.isBlank()) return
        if (firstTextAt == 0L) firstTextAt = System.nanoTime()
        buffer.append(delta)
        drain(final = false)
    }

    suspend fun finish() {
        drain(final = true)
        queue.close()
        worker.join()
        metrics.inc("tts.sentences", sentences.toLong())
    }

    fun cancel(stopEngine: Boolean = false) {
        try { queue.close() } catch (_: Throwable) {}
        worker.cancel()
        if (stopEngine) scope.launch { try { speech.stopTts() } catch (_: Throwable) {} }
        metrics.inc("tts.cancelled")
    }

    private fun drain(final: Boolean) {
        while (true) {
            val text = buffer.toString()
            if (text.isBlank()) { buffer.clear(); return }
            val first = !firstPartQueued
            val cut = findBoundary(text, final, first)
            if (cut <= 0) return
            val sentence = SpeechTextNormalizer.normalize(text.substring(0, cut)).trim()
            buffer.delete(0, cut)
            if (sentence.isBlank() || sentence == lastEmitted) continue
            lastEmitted = sentence
            for (part in segment(sentence, first)) {
                queue.trySend(part.take(400))
                firstPartQueued = true
            }
        }
    }

    /** Keep the first audible fragment short and meaningful. */
    private fun segment(sentence: String, first: Boolean): List<String> {
        // Short fragments synthesize faster than they play, so the next one is
        // ready before the current one ends. The old 64-character tail made a
        // long sentence take longer to synthesize than to speak, which left a
        // multi-second silence after the first phrase.
        val maxChars = if (first) 28 else 22
        if (sentence.length <= maxChars) return listOf(sentence)
        val clauses = sentence.split(Regex("(?<=[,;:—–])\\s+"))
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (clause in clauses) {
            if (current.isNotEmpty() && current.length + clause.length + 1 > maxChars) {
                out += current.toString().trim()
                current.clear()
            }
            if (clause.length > maxChars) {
                var rest = clause
                while (rest.length > maxChars) {
                    var at = rest.lastIndexOf(' ', maxChars)
                    if (at < maxChars / 2) {
                        // Never cut a word in half. If the next safe space is
                        // farther away, keep the whole word in one fragment.
                        at = rest.indexOf(' ', maxChars)
                        if (at < 0) break
                    }
                    out += rest.substring(0, at).trim()
                    rest = rest.substring(at).trim()
                }
                if (rest.isNotBlank()) current.append(rest)
            } else {
                if (current.isNotEmpty()) current.append(' ')
                current.append(clause)
            }
        }
        if (current.isNotBlank()) out += current.toString().trim()
        return out.ifEmpty { listOf(sentence) }
    }

    /** Returns the end index of a complete sentence, or -1. */
    private fun findBoundary(text: String, final: Boolean, first: Boolean): Int {
        // The first fragment must arrive quickly, but an 8-character fragment
        // sounds choppy and leaves too little audio to cover the synthesis of
        // the next one. Prefer a natural comma or a word boundary around
        // 15-30 characters; the engine still starts well under a second later.
        if (first) {
            val comma = text.indexOfFirst {
                it == ',' || it == ';' || it == ':' || it == '\n' || it == '—' || it == '–'
            }
            if (comma in 10..34) return comma + 1
            val space = text.indexOf(' ', 14)
            if (space in 14..34) return space
            if (text.length >= 36) {
                val at = text.lastIndexOf(' ', 36)
                if (at >= 14) return at
            }
        }
        val softMin = if (first) 10 else 28
        var soft = -1
        for (i in text.indices) {
            val c = text[i]
            if (i >= softMin && (c == ',' || c == ';' || c == ':' || c == '\n' || c == '—' || c == '–')) {
                soft = i + 1
                break
            }
        }
        if (soft > 0 && (!first || soft <= 34)) return soft
        if (!first && text.length >= 90) {
            val at = text.lastIndexOf(' ', 90)
            if (at >= 28) return at
        }
        val punctuation = charArrayOf('.', '!', '?', '…')
        var last = -1
        for (i in text.indices) {
            if (text[i] in punctuation) {
                val next = text.getOrNull(i + 1)
                if (next == null || next.isWhitespace() || next == '"' || next == '»' || next == ')') {
                    if (i + 1 >= 4 && !isAbbreviation(text, i)) last = i + 1
                }
            }
            if (text[i] == '\n' && i > 20) last = i
        }
        if (last > 0) return last
        return if (final) text.length else -1
    }

    private fun isAbbreviation(text: String, dot: Int): Boolean {
        val prefix = text.substring(maxOf(0, dot - 4), dot).lowercase()
        return prefix.endsWith("т.д") || prefix.endsWith("т.е") || prefix.endsWith("др") ||
            prefix.endsWith("г") || prefix.endsWith("ул") || prefix.endsWith("рис") ||
            prefix.endsWith("стр") || Regex("\\d").matches(prefix.takeLast(1))
    }
}

object SpeechTextNormalizer {
    private val months = listOf(
        "января", "февраля", "марта", "апреля", "мая", "июня",
        "июля", "августа", "сентября", "октября", "ноября", "декабря",
    )

    fun normalize(raw: String): String {
        var s = raw
        s = s.replace(Regex("```[\\s\\S]*?```"), " ")
        s = s.replace(Regex("`([^`]*)`"), "$1")
        s = s.replace(Regex("!\\[([^]]*)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("https?://\\S+"), "ссылка")
        s = s.replace(Regex("[*_#>|]+"), " ")
        s = s.replace(Regex("(?m)^\\s*[-–—•]\\s+"), "")
        s = s.replace("т.д.", "так далее").replace("т.е.", "то есть")
        s = s.replace("т.к.", "так как").replace("др.", "другое")
        s = s.replace(Regex("(\\d{1,2})[./](\\d{1,2})[./](\\d{2,4})"), { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val month = m.groupValues[2].toIntOrNull() ?: return@replace m.value
            val year = m.groupValues[3]
            if (month in 1..12) "$day ${months[month - 1]} $year" else m.value
        })
        s = s.replace(Regex("(\\d+)\\s*%"), { m ->
            val n = m.groupValues[1].toLongOrNull() ?: 0
            val word = when {
                n % 10 == 1L && n % 100 != 11L -> "процент"
                n % 10 in 2..4 && n % 100 !in 12..14 -> "процента"
                else -> "процентов"
            }
            "${m.groupValues[1]} $word"
        })
        s = s.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
        s = s.replace(Regex("\\n+"), ". ")
        s = s.replace(Regex(":\\s*\\.\\s*"), ": ")
        s = s.replace(Regex("\\.\\s*\\.+"), ".")
        return s.trim()
    }
}
