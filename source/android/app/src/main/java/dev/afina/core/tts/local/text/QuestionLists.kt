// Minimal subset of RuVoice's QuestionLists, ported from
// https://github.com/kost-t-human/ruvoice-tts (CC BY-NC-SA 4.0).
package dev.afina.core.tts.local.text

interface QuestionLists {
    val whForms: Set<String>
    val leadingFillers: Set<String>
    val tagRe: Regex
    val altRe: Regex
    val notWhRe: Regex? get() = null
    fun verb(w: String, morph: Any?): Boolean = false
}
