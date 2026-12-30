package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

// The parameters of the tools of [AiMixLibrary]: how they are declared to the model, and how
// what the model wrote is read. Nothing the model writes is trusted to have the right type.

/** What the model wrote cannot be served. The message goes back to the model. */
internal class BadArgument(message: String) : Exception(message)

internal fun toolArguments(json: Json, text: String): JsonObject {
    if (text.isBlank()) return JsonObject(emptyMap())
    return try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: throw BadArgument("the arguments are not a JSON object")
}

internal fun schema(required: String, properties: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties", properties)
    putJsonArray("required") { add(required) }
    put("additionalProperties", false)
}

private fun JsonObjectBuilder.property(name: String, type: String, description: String? = null, more: JsonObjectBuilder.() -> Unit = {}) {
    putJsonObject(name) {
        put("type", type)
        description?.let { put("description", it) }
        more()
    }
}

internal fun JsonObjectBuilder.text(name: String, description: String) = property(name, "string", description)

internal fun JsonObjectBuilder.genre() =
    text("genre", "Only music by artists of this genre, as one English genre name such as jazz or deep house.")

internal fun JsonObjectBuilder.years() {
    property("year_from", "integer", "Only music of albums from this year on. A reissue or a compilation carries its own, later year.")
    property("year_to", "integer", "Only music of albums up to this year.")
}

internal fun JsonObjectBuilder.flag(name: String, description: String) = property(name, "boolean", description)

internal fun JsonObjectBuilder.limit(max: Int) = property("limit", "integer", "At most $max.")

internal fun JsonObjectBuilder.choice(name: String, values: Collection<String>) =
    property(name, "string") { putJsonArray("enum") { values.forEach { add(it) } } }

internal fun JsonObject.textArgument(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::oneLine)?.takeIf { it.isNotEmpty() }?.let { cutText(it, MAX_ARGUMENT_CHARS) }

internal fun JsonObject.flagArgument(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true

private fun JsonObject.intArgument(key: String): Int? = (this[key] as? JsonPrimitive)?.doubleOrNull?.toInt()

internal fun JsonObject.limitArgument(default: Int, max: Int): Int = (intArgument("limit") ?: default).coerceIn(1, max)

/** The years asked for, open at the end the model left out, or null when it named none. */
internal fun JsonObject.yearsArgument(): IntRange? {
    // Zero is what some models write for "not given".
    val from = intArgument("year_from")?.takeIf { it > 0 }
    val to = intArgument("year_to")?.takeIf { it > 0 }
    if (from == null && to == null) return null
    val years = (from ?: 0)..(to ?: Int.MAX_VALUE)
    if (years.isEmpty()) throw BadArgument("year_to is before year_from")
    return years
}

private const val MAX_ARGUMENT_CHARS = 120
