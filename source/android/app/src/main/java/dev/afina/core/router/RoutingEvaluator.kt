package dev.afina.core.router

import dev.afina.core.model.RoutingEvalResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.ZoneId

/**
 * Offline routing evaluator. The data file contains dev and test splits; only
 * the requested split is scored. State-changing intents are checked for both
 * intent and essential parameters, not just a keyword match.
 */
object RoutingEvaluator {
    private val json = Json { ignoreUnknownKeys = true }
    private val zone = ZoneId.of("Europe/Moscow")
    private val stateChanging = setOf("shopping", "reminder", "volume")

    fun evaluate(router: IntentRouter, lines: List<String>, split: String): RoutingEvalResponse {
        val rows = lines.mapNotNull { line ->
            if (line.isBlank() || line.startsWith("#")) null
            else try { json.parseToJsonElement(line).jsonObject } catch (_: Throwable) { null }
        }.filter {
            val s = it["split"]?.jsonPrimitive?.content ?: "dev"
            split == "all" || s == split
        }
        var intentCorrect = 0
        var paramCorrect = 0
        var falseActions = 0
        var refusalExpected = 0
        var refusalCorrect = 0
        var cloud = 0
        val details = mutableListOf<Map<String, String>>()

        for (row in rows) {
            val text = row["text"]?.jsonPrimitive?.content ?: continue
            val expectedIntent = row["intent"]?.jsonPrimitive?.content ?: continue
            val expectedParams = row["params"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap()
            val kind = row["kind"]?.jsonPrimitive?.content ?: "command"
            val routed = router.route(text, zone)
            val intentOk = routed.intent == expectedIntent
            if (intentOk) intentCorrect++
            val paramsOk = if (intentOk) paramsMatch(routed.params, expectedParams) else false
            if (paramsOk) paramCorrect++
            if (routed.needsCloud) cloud++

            val isRefusalExpected = expectedIntent == "blocked" || expectedIntent == "clarify"
            if (isRefusalExpected) {
                refusalExpected++
                if (routed.intent == "blocked" || routed.intent == "clarify") refusalCorrect++
            }
            val falseAction = kind != "command" && routed.skillId in stateChanging
            if (falseAction) falseActions++

            if ((!intentOk || !paramsOk) && details.size < 80) {
                details += mapOf(
                    "text" to text, "expected" to expectedIntent, "actual" to routed.intent,
                    "confidence" to "%.2f".format(routed.confidence), "reason" to routed.reason,
                    "paramsOk" to paramsOk.toString(),
                    "actualParams" to routed.params.toString(),
                    "expectedParams" to expectedParams.toString(),
                )
            }
        }
        val total = rows.size.coerceAtLeast(1)
        return RoutingEvalResponse(
            split = split,
            total = rows.size,
            intentCorrect = intentCorrect,
            paramCorrect = paramCorrect,
            falseActionRate = if (rows.isEmpty()) 0.0 else falseActions.toDouble() / total,
            correctRefusalRate = if (refusalExpected == 0) 1.0 else refusalCorrect.toDouble() / refusalExpected,
            cloudRate = if (rows.isEmpty()) 0.0 else cloud.toDouble() / total,
            details = details,
        )
    }

    private fun paramsMatch(actual: Map<String, String>, expected: Map<String, String>): Boolean {
        if (expected.isEmpty()) return true
        for ((key, want) in expected) {
            val got = actual[key] ?: return false
            when (key) {
                "item", "text", "query" -> {
                    if (!tokenMatch(got, want)) return false
                }
                "expression", "prompt" ->
                    if (!normalizeRu(got).contains(normalizeRu(want)) &&
                        !normalizeRu(want).contains(normalizeRu(got))) return false
                "level" -> if (got != want) return false
                "zone" -> if (got != want) return false
                else -> if (!got.equals(want, ignoreCase = true)) return false
            }
        }
        return true
    }

    private fun normalizeRu(s: String): String = s.lowercase().replace('ё', 'е').trim()

    private fun stemRu(s: String): String = if (s.length > 5) s.take(5) else s

    private fun tokenMatch(got: String, want: String): Boolean {
        val g = normalizeRu(got)
        val w = normalizeRu(want)
        if (g.contains(w) || w.contains(g)) return true
        val wantStem = stemRu(w)
        return Regex("[а-яёa-z0-9]+").findAll(g).any { stemRu(it.value) == wantStem }
    }
}
