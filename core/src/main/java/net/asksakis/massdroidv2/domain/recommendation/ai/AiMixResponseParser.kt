package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** One line of the model's answer, read as it arrives. */
sealed interface AiMixLine {
    /**
     * The first line of a set: its [name], a short title the listener sees, and its [theme], the
     * direction that later prompts avoid. A model may send only one of the two. [tracks] or
     * [minutes] is the length the request of a described mix asks for, when it asks for one.
     */
    data class Header(val name: String?, val theme: String?, val tracks: Int? = null, val minutes: Int? = null) : AiMixLine

    /**
     * One track of the set, in play order. [altTitle] is the same title in another script or
     * spelling, for example the Latin transliteration of a Greek title, which the model gives
     * when the title is commonly written both ways.
     */
    data class Pick(val artist: String, val title: String, val altTitle: String? = null) : AiMixLine

    /**
     * An artist that fits a described mix, given without a title because the model was not sure
     * of one. The repair round lists the artist's tracks for the model to choose from.
     */
    data class ArtistOnly(val artist: String) : AiMixLine

    /**
     * A track the model looked up, by the id the lookup gave it. [named] is the same track by its
     * names, when the model wrote them too, for an id that is not known.
     */
    data class Listed(val id: String, val named: Pick?) : AiMixLine

    /** The model's answer to a described mix whose text does not describe music: `{"refused": true}`. */
    data object Refused : AiMixLine
}

/** The longest mix name and theme kept. Both are shown or stored, and a longer text is no title. */
internal const val MAX_MIX_NAME_CHARS = 40
internal const val MAX_MIX_THEME_CHARS = 60

/** Longest name or title accepted from the model. A longer value is not a track name. */
private const val MAX_FIELD_LENGTH = 200

/** The mark the prompt puts after the listener's own tracks, which a model may copy into its answer. */
private val ECHOED_OWN_MARK = Regex("""\s*\[own]\s*$""", RegexOption.IGNORE_CASE)

/**
 * Reads one line of the answer. The prompt asks for one JSON object per line. Models also send
 * the objects as a JSON array, on one line or spread over several, with code fences or a
 * sentence of prose around them. Every object that is a header, a track or a refusal is
 * returned, in order, and anything else is ignored, so the stream goes on. Only the fields
 * `id`, `artist`, `title`, `alt_title`, `name`, `theme`, `tracks`, `minutes` and `refused`
 * are ever read.
 */
internal fun parseAiMixLines(line: String, json: Json): List<AiMixLine> {
    val text = line.trim()
    if (text.startsWith("[") && text.endsWith("]")) {
        val array = parse(text, json) as? JsonArray
        if (array != null) return array.mapNotNull { (it as? JsonObject)?.toLine() }
    }
    return listOfNotNull(parseAiMixLine(text, json))
}

/** A link a model with web search puts after or inside a line, with the brackets around it. */
private val CITATION = Regex("""\s*\(?\[[^\[\]]*]\(https?://[^\s)]*\)\)?""")

/** [line] without the source links of a web search, which would make the object on it unreadable. */
internal fun withoutCitations(line: String): String = line.replace(CITATION, "")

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
    val pick = if (artist != null && title != null) {
        val altTitle = text("alt_title")?.replace(ECHOED_OWN_MARK, "")
            ?.takeIf { it.isNotEmpty() && !isSameTitle(it, title) }
        AiMixLine.Pick(artist, title, altTitle)
    } else {
        null
    }
    text("id")?.let { return AiMixLine.Listed(it, pick) }
    if (pick != null) return pick
    if ((this["refused"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true") return AiMixLine.Refused
    if (artist != null && keys.none { it == "title" || it == "name" || it == "theme" }) return AiMixLine.ArtistOnly(artist)
    val name = text("name")?.let { cutText(it, MAX_MIX_NAME_CHARS) }?.takeIf { it.isNotEmpty() }
    val theme = text("theme")?.let { cutText(it, MAX_MIX_THEME_CHARS) }?.takeIf { it.isNotEmpty() }
    val tracks = positive("tracks")
    val minutes = positive("minutes")
    return if (listOf(name, theme, tracks, minutes).all { it == null }) null else AiMixLine.Header(name, theme, tracks, minutes)
}

private fun JsonObject.positive(key: String): Int? = (this[key] as? JsonPrimitive)?.doubleOrNull?.toInt()?.takeIf { it > 0 }

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.let(::oneLine)
        ?.takeIf { it.isNotEmpty() && it.length <= MAX_FIELD_LENGTH }
