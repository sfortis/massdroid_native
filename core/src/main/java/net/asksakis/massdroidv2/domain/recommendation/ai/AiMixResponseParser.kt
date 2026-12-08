package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One line of the model's answer, read as it arrives. */
sealed interface AiMixLine {
    /** The direction the model chose for the set, stated once before the tracks. */
    data class Theme(val text: String) : AiMixLine

    /** One track of the set, in play order. */
    data class Pick(val artist: String, val title: String) : AiMixLine
}

/** Longest name or title accepted from the model. A longer value is not a track name. */
private const val MAX_FIELD_LENGTH = 200
private val FIELD_SPACE = Regex("\\s+")

/** The mark the prompt puts after the listener's own tracks, which a model may copy into its answer. */
private val ECHOED_OWN_MARK = Regex("""\s*\[own]\s*$""", RegexOption.IGNORE_CASE)

/**
 * Reads one line of the answer. The prompt asks for one JSON object per line. Models also send
 * the objects as a JSON array, on one line or spread over several, with code fences or a
 * sentence of prose around them. Every object that is a theme or a track is returned, in order,
 * and anything else is ignored, so the stream goes on.
 */
internal fun parseAiMixLines(line: String, json: Json): List<AiMixLine> {
    val text = line.trim()
    if (text.startsWith("[") && text.endsWith("]")) {
        val array = parse(text, json) as? JsonArray
        if (array != null) return array.mapNotNull { (it as? JsonObject)?.toLine() }
    }
    return listOfNotNull(parseAiMixLine(text, json))
}

/** Reads a line that holds one object, with or without the punctuation of an array around it. */
internal fun parseAiMixLine(line: String, json: Json): AiMixLine? {
    val text = line.trim().removePrefix("[").trimEnd { it == ',' || it == ']' || it.isWhitespace() }.trim()
    if (!text.startsWith("{") || !text.endsWith("}")) return null
    return (parse(text, json) as? JsonObject)?.toLine()
}

private fun parse(text: String, json: Json): JsonElement? =
    try {
        json.parseToJsonElement(text)
    } catch (_: SerializationException) {
        null
    }

private fun JsonObject.toLine(): AiMixLine? {
    val artist = text("artist")
    val title = text("title")?.replace(ECHOED_OWN_MARK, "")?.takeIf { it.isNotEmpty() }
    if (artist != null && title != null) return AiMixLine.Pick(artist, title)
    return text("theme")?.let { AiMixLine.Theme(it) }
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.replace(FIELD_SPACE, " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it.length <= MAX_FIELD_LENGTH }
