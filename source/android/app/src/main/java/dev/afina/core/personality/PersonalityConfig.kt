package dev.afina.core.personality

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

enum class PersonalityAddress(val wire: String) {
    INFORMAL("ты"),
    FORMAL("вы"),
}

enum class PersonalityTone(val wire: String) {
    FRIENDLY("friendly"),
    RESERVED("reserved"),
}

enum class PersonalityDisagreement(val wire: String) {
    DIRECT("direct"),
    GENTLE("gentle"),
}

enum class PersonalityHumor(val wire: String) {
    LIGHT("light"),
    NONE("none"),
}

enum class PersonalityInitiative(val wire: String) {
    LOW("low"),
    MODERATE("moderate"),
    HIGH("high"),
}

/**
 * Installation-wide character profile. It is intentionally independent of
 * provider profiles and users: names and personal facts come only from the
 * current request's allowed user context, never from this object.
 */
data class PersonalityProfile(
    val address: PersonalityAddress = PersonalityAddress.INFORMAL,
    val tone: PersonalityTone = PersonalityTone.FRIENDLY,
    val disagreement: PersonalityDisagreement = PersonalityDisagreement.DIRECT,
    val humor: PersonalityHumor = PersonalityHumor.LIGHT,
    val initiative: PersonalityInitiative = PersonalityInitiative.MODERATE,
)

/**
 * Tolerant JSON codec and legacy reader for the existing personality_config
 * row. New tokens are stable English keys; old free-form `tone` and
 * `initiative` values are mapped when possible. Missing, corrupt or unknown
 * values never throw and fall back to the starter profile field by field.
 */
object PersonalityConfig {
    const val VERSION = 1

    fun defaults(): PersonalityProfile = PersonalityProfile()

    fun normalize(profile: PersonalityProfile): PersonalityProfile = profile

    fun encode(profile: PersonalityProfile): String = buildJsonObject {
        put("version", VERSION)
        put("address", profile.address.wire)
        put("tone", profile.tone.wire)
        put("disagreement", profile.disagreement.wire)
        put("humor", profile.humor.wire)
        put("initiative", profile.initiative.wire)
    }.toString()

    fun decode(raw: String?): PersonalityProfile {
        val fallback = defaults()
        if (raw.isNullOrBlank()) return fallback
        val obj = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: Throwable) {
            null
        } ?: return fallback
        return PersonalityProfile(
            address = decodeAddress(obj["address"]) ?: fallback.address,
            tone = decodeTone(obj["tone"]) ?: fallback.tone,
            disagreement = decodeDisagreement(obj["disagreement"]) ?: fallback.disagreement,
            humor = decodeHumor(obj["humor"]) ?: fallback.humor,
            initiative = decodeInitiative(obj["initiative"]) ?: fallback.initiative,
        )
    }

    private fun text(value: JsonElement?): String? =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    private fun decodeAddress(value: JsonElement?): PersonalityAddress? {
        val t = text(value) ?: return null
        return when (t) {
            "ты", "ty", "informal", "ты-form" -> PersonalityAddress.INFORMAL
            "вы", "vy", "formal", "вы-form" -> PersonalityAddress.FORMAL
            else -> null
        }
    }

    private fun decodeTone(value: JsonElement?): PersonalityTone? {
        val t = text(value) ?: return null
        return when {
            t == "friendly" || t.contains("friendly") || t.contains("warm") ||
                t.contains("друж") || t.contains("тёпл") || t.contains("тепл") ->
                PersonalityTone.FRIENDLY
            t == "reserved" || t.contains("reserved") || t.contains("calm") ||
                t.contains("precise") || t.contains("honest") || t.contains("strict") ||
                t.contains("сдерж") || t.contains("спокой") ->
                PersonalityTone.RESERVED
            else -> null
        }
    }

    private fun decodeDisagreement(value: JsonElement?): PersonalityDisagreement? {
        val t = text(value) ?: return null
        return when {
            t == "direct" || t.contains("direct") || t.contains("firm") ||
                t.contains("прям") -> PersonalityDisagreement.DIRECT
            t == "gentle" || t.contains("gentle") || t.contains("soft") ||
                t.contains("tact") || t.contains("мягк") || t.contains("такт") ->
                PersonalityDisagreement.GENTLE
            else -> null
        }
    }

    private fun decodeHumor(value: JsonElement?): PersonalityHumor? {
        val t = text(value) ?: return null
        return when {
            t == "light" || t == "true" || t == "да" || t.contains("light") ||
                t.contains("irony") || t.contains("ирон") || t.contains("лёгк") || t.contains("легк") ->
                PersonalityHumor.LIGHT
            t == "none" || t == "off" || t == "false" || t == "нет" ||
                t == "без" || t.contains("none") || t.contains("без") || t.contains("сух") ->
                PersonalityHumor.NONE
            else -> null
        }
    }

    private fun decodeInitiative(value: JsonElement?): PersonalityInitiative? {
        val t = text(value) ?: return null
        return when {
            t == "low" || t == "quiet" || t.contains("низк") || t.contains("сдерж") ->
                PersonalityInitiative.LOW
            t == "moderate" || t == "medium" || t == "normal" ||
                t.contains("умерен") || t.contains("средн") ->
                PersonalityInitiative.MODERATE
            t == "high" || t == "active" || t.contains("высок") || t.contains("активн") ->
                PersonalityInitiative.HIGH
            else -> null
        }
    }
}
