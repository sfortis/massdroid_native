package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName

/**
 * What the repair prompt says about the set. A described mix gives the listener's [request]
 * only. A plain mix gives its [name], its [theme] and the tracks of the set so far, because the
 * model cannot choose what fits a set from its name alone.
 */
internal data class RepairContext(
    val request: String?,
    val name: String?,
    val theme: String?,
    val setSoFar: List<Track>,
)

/** The most tracks of the set so far that the repair prompt of a plain mix lists. */
internal const val REPAIR_SET_LINES = 15

/**
 * Builds the prompt of the repair round: the set, then every artist with its numbered tracks.
 * A missed pick carries the title the model asked for, which tells what kind of track it meant.
 * Every name and title goes through [promptName], and the request through [sanitizeMixRequest].
 */
internal fun buildAiRepairPrompt(context: RepairContext, artists: List<RepairArtist>): AiMixPrompt {
    val blocks = buildList {
        val request = context.request?.let(::sanitizeMixRequest)?.takeIf { it.isNotEmpty() }
        if (request != null) {
            add(AiMixPromptText.REPAIR_DESCRIBED.replace("{request}", request))
        } else {
            setBlock(context)?.let(::add)
        }
        add(AiMixPromptText.REPAIR_RULES)
        add(artists.joinToString("\n\n", transform = ::artistBlock))
        add(AiMixPromptText.REPAIR_OUTPUT)
    }
    return AiMixPrompt(system = AiMixPromptText.SYSTEM, user = blocks.joinToString("\n\n"))
}

/** The name and theme of a plain mix, from the parts the answer gave, and its first tracks; null when there is none of them. */
private fun setBlock(context: RepairContext): String? {
    val name = context.name?.let(::promptName).orEmpty()
    val theme = context.theme?.let(::promptName).orEmpty()
    // Each placeholder is filled once, so a name that holds "{theme}" stays as it is.
    val header = when {
        name.isNotEmpty() && theme.isNotEmpty() -> PLACEHOLDER.replace(AiMixPromptText.REPAIR_PLAIN) {
            if (it.groupValues[1] == "name") name else theme
        }
        name.isNotEmpty() -> AiMixPromptText.REPAIR_PLAIN_NAME.replace("{name}", name)
        theme.isNotEmpty() -> AiMixPromptText.REPAIR_PLAIN_THEME.replace("{theme}", theme)
        else -> null
    }
    val lines = context.setSoFar.take(REPAIR_SET_LINES)
        .map { "- ${promptName(trackFirstArtistName(it))} - ${promptName(it.name)}" }
    val set = if (lines.isEmpty()) null else AiMixPromptText.REPAIR_SET_HEADER + "\n" + lines.joinToString("\n")
    return listOfNotNull(header, set).joinToString("\n").ifEmpty { null }
}

private val PLACEHOLDER = Regex("""\{(name|theme)\}""")

private fun artistBlock(artist: RepairArtist): String {
    val missed = artist.missedTitle?.let(::promptName)?.takeIf { it.isNotEmpty() }
    val head = "Artist ${artist.label}: ${promptName(artist.name)}" +
        (missed?.let { AiMixPromptText.REPAIR_MISSED_NOTE.replace("{title}", it) }.orEmpty())
    val tracks = artist.tracks.mapIndexed { index, track ->
        val album = track.albumName.let(::promptName).takeIf { it.isNotEmpty() }
        " ${index + 1}. ${promptName(track.name)}${album?.let { " (album: $it)" }.orEmpty()}"
    }
    return (listOf(head) + tracks).joinToString("\n")
}

/**
 * The tracks the model chose, in the order of its answer. Each line names an artist (see
 * [answeredArtist]) and a track number, or null for none. An artist that is not listed, a number
 * out of range, a second line for the same artist, and anything else are ignored.
 */
internal fun parseRepairAnswer(lines: List<String>, artists: List<RepairArtist>, json: Json): List<Track> {
    val answered = HashSet<String>()
    val chosen = mutableListOf<Track>()
    for (obj in lines.flatMap { repairObjects(it, json) }) {
        val artist = answeredArtist(obj, artists) ?: continue
        if (!answered.add(artist.label)) continue
        val number = (obj["track"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.intOrNull ?: it.content.trim().toIntOrNull() }
            ?: continue
        artist.tracks.getOrNull(number - 1)?.let(chosen::add)
    }
    return chosen
}

/**
 * The artist an answer object is about. The label counts first. A model may also repeat the
 * heading of the artist ("Artist 3", "Artist 3: Name", "3: Name") or give the name alone; a name
 * that two listed artists share names neither.
 */
private fun answeredArtist(obj: JsonObject, artists: List<RepairArtist>): RepairArtist? {
    val text = (obj["artist"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim() ?: return null
    fun labelled(label: String) = artists.firstOrNull { it.label.equals(label, ignoreCase = true) }
    labelled(text)?.let { return it }
    HEADING.matchEntire(text)?.let { heading -> labelled(heading.groupValues[1])?.let { return it } }
    val key = artistNameKey(text)
    return if (key.isEmpty()) null else artists.filter { artistNameKey(it.name) == key }.singleOrNull()
}

/** The heading [artistBlock] writes, with or without the name. */
private val HEADING = Regex("""(?:artist\s+)?(\w+)\s*(?::.*)?""", RegexOption.IGNORE_CASE)

/**
 * What the lines of a repair answer were, for the log: an answer that chose
 * nothing can be one that refused every artist or one in a form that is not read. The first few
 * artists that are not known are added as the model wrote them, cleaned and cut, to show that form.
 */
internal fun describeRepairAnswer(lines: List<String>, artists: List<RepairArtist>, json: Json): String {
    val objects = lines.flatMap { repairObjects(it, json) }
    val unknown = objects.filter { answeredArtist(it, artists) == null }
    val refused = objects.count { it["track"] is JsonNull }
    return "${lines.size} lines, ${objects.size} read, ${unknown.size} for an unknown artist, $refused with no track" +
        unknown.take(LOGGED_UNKNOWN_ARTISTS).joinToString("") { " <${promptName(it["artist"].toString()).take(LOGGED_ARTIST_CHARS)}>" }
}

private const val LOGGED_UNKNOWN_ARTISTS = 3
private const val LOGGED_ARTIST_CHARS = 40

/** The objects of one answer line, which may be one object, an array of them, or text with an object in it. */
private fun repairObjects(line: String, json: Json): List<JsonObject> {
    val text = line.trim()
    if (text.startsWith("[") && text.endsWith("]")) {
        (parse(text, json) as? JsonArray)?.let { array -> return array.mapNotNull { it as? JsonObject } }
    }
    val one = text.removePrefix("[").trimEnd { it == ',' || it == ']' || it.isWhitespace() }.trim()
    if (!one.startsWith("{") || !one.endsWith("}")) return emptyList()
    return listOfNotNull(parse(one, json) as? JsonObject)
}

private fun parse(text: String, json: Json): JsonElement? =
    try {
        json.parseToJsonElement(text)
    } catch (_: SerializationException) {
        null
    }
