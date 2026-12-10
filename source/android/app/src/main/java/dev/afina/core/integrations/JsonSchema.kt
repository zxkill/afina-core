package dev.afina.core.integrations

import kotlinx.serialization.json.*

/**
 * Small, dependency-free validator for the JSON Schema subset used by module
 * manifests: object/array/string/number/integer/boolean, properties, required,
 * enum, minimum/maximum, minLength/maxLength and items.
 *
 * It deliberately ignores annotations (`description`, `title`, `format`) and
 * unknown keywords. Tools receive only validated arguments; secrets and raw
 * arguments never leave the runtime.
 */
data class SchemaCheck(
    val ok: Boolean,
    val value: JsonElement,
    val error: String? = null,
)

object JsonSchema {

    fun validate(value: JsonElement, schema: JsonElement?, coerce: Boolean = true): SchemaCheck {
        if (schema == null || schema is JsonNull) return SchemaCheck(true, value)
        val obj = schema as? JsonObject ?: return SchemaCheck(true, value)
        return check(value, obj, coerce)
    }

    /** Builds a JSON object from string parameters; the validator coerces types. */
    fun fromStrings(params: Map<String, String>): JsonObject = buildJsonObject {
        for ((key, value) in params) {
            if (key.startsWith("_")) continue
            put(key, JsonPrimitive(value))
        }
    }

    private fun check(value: JsonElement, schema: JsonObject, coerce: Boolean): SchemaCheck {
        val types = typesOf(schema)
        if (value is JsonNull) {
            return if ("null" in types || types.isEmpty()) SchemaCheck(true, value)
            else SchemaCheck(false, value, "type:null")
        }

        val enumValues = schema["enum"] as? JsonArray
        if (enumValues != null && enumValues.none { primitiveEquals(it, value) }) {
            return SchemaCheck(false, value, "enum:${value}")
        }

        var current = value
        if (coerce && value is JsonPrimitive && value.isString) {
            val text = value.content.trim()
            val coerced: JsonElement? = when {
                "integer" in types -> text.toLongOrNull()?.let { JsonPrimitive(it) }
                "number" in types -> text.toDoubleOrNull()?.let { JsonPrimitive(it) }
                "boolean" in types -> when (text.lowercase()) {
                    "true", "1", "yes" -> JsonPrimitive(true)
                    "false", "0", "no" -> JsonPrimitive(false)
                    else -> null
                }
                else -> null
            }
            if (coerced != null) current = coerced
        }
        val checkedValue = current

        if (types.isNotEmpty()) {
            val actual = actualType(checkedValue)
            if (actual !in types) {
                // A whole number satisfies both integer and number.
                val compatible = (actual == "integer" && "number" in types) ||
                    (actual == "number" && "integer" in types &&
                        (checkedValue as? JsonPrimitive)?.doubleOrNull?.let { it % 1.0 == 0.0 } == true)
                if (!compatible) return SchemaCheck(false, checkedValue, "type:$actual:expected_${types.joinToString("|")}")
            }
        }

        return when (checkedValue) {
            is JsonObject -> checkObject(checkedValue, schema, coerce)
            is JsonArray -> checkArray(checkedValue, schema, coerce)
            is JsonPrimitive -> checkPrimitive(checkedValue, schema)
            else -> SchemaCheck(true, checkedValue)
        }
    }

    private fun checkObject(value: JsonObject, schema: JsonObject, coerce: Boolean): SchemaCheck {
        val properties = schema["properties"] as? JsonObject
        val required = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        for (name in required) {
            if (value[name] == null || value[name] is JsonNull) {
                return SchemaCheck(false, value, "required:$name")
            }
        }
        val out = linkedMapOf<String, JsonElement>()
        for ((name, element) in value) {
            val propertySchema = properties?.get(name) as? JsonObject
            if (propertySchema == null) {
                if (schema["additionalProperties"] is JsonPrimitive &&
                    (schema["additionalProperties"] as JsonPrimitive).contentOrNull == "false" &&
                    properties != null
                ) {
                    return SchemaCheck(false, value, "unexpected:$name")
                }
                out[name] = element
                continue
            }
            val checked = check(element, propertySchema, coerce)
            if (!checked.ok) return SchemaCheck(false, value, "${name}.${checked.error}")
            out[name] = checked.value
        }
        return SchemaCheck(true, JsonObject(out))
    }

    private fun checkArray(value: JsonArray, schema: JsonObject, coerce: Boolean): SchemaCheck {
        val items = schema["items"] as? JsonObject ?: return SchemaCheck(true, value)
        val out = mutableListOf<JsonElement>()
        value.forEachIndexed { index, element ->
            val checked = check(element, items, coerce)
            if (!checked.ok) return SchemaCheck(false, value, "items[$index].${checked.error}")
            out += checked.value
        }
        return SchemaCheck(true, JsonArray(out))
    }

    private fun checkPrimitive(value: JsonPrimitive, schema: JsonObject): SchemaCheck {
        if (value.isString) {
            val text = value.content
            val min = schema["minLength"]?.jsonPrimitive?.intOrNull
            val max = schema["maxLength"]?.jsonPrimitive?.intOrNull
            if (min != null && text.length < min) return SchemaCheck(false, value, "minLength")
            if (max != null && text.length > max) return SchemaCheck(false, value, "maxLength")
        }
        if (!value.isString && value != JsonNull) {
            val number = value.doubleOrNull
            if (number != null) {
                val min = schema["minimum"]?.jsonPrimitive?.doubleOrNull
                val max = schema["maximum"]?.jsonPrimitive?.doubleOrNull
                if (min != null && number < min) return SchemaCheck(false, value, "minimum")
                if (max != null && number > max) return SchemaCheck(false, value, "maximum")
            }
        }
        return SchemaCheck(true, value)
    }

    private fun typesOf(schema: JsonObject): Set<String> {
        val type = schema["type"] ?: return emptySet()
        return when (type) {
            is JsonPrimitive -> setOf(type.content)
            is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            else -> emptySet()
        }
    }

    private fun actualType(value: JsonElement): String = when (value) {
        is JsonNull -> "null"
        is JsonObject -> "object"
        is JsonArray -> "array"
        is JsonPrimitive -> when {
            value.isString -> "string"
            value.content == "true" || value.content == "false" -> "boolean"
            value.content.toLongOrNull() != null -> "integer"
            value.content.toDoubleOrNull() != null -> "number"
            else -> "string"
        }
    }

    private fun primitiveEquals(a: JsonElement, b: JsonElement): Boolean {
        val pa = a as? JsonPrimitive ?: return false
        val pb = b as? JsonPrimitive ?: return false
        if (pa.isString != pb.isString) return false
        return pa.content == pb.content
    }
}
