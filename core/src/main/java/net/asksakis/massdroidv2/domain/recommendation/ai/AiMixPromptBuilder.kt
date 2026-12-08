package net.asksakis.massdroidv2.domain.recommendation.ai

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class AiMixPrompt(val system: String, val user: String)

/** A name longer than this is cut: no real artist or title needs more, and the prompt stays bounded. */
private const val MAX_NAME_CHARS = 120
private val WHITESPACE = Regex("\\s+")
private const val WEEKDAY_TIME_PATTERN = "EEEE, HH:mm"

/**
 * Builds the prompt of a new mix. [count] is the number of tracks asked for, and [ownCount] how
 * many of the listener's own reusable tracks the mix may contain; it is capped at the number of
 * reusable tracks the material holds. [localNow] is the listener's wall clock.
 *
 * Only artist names, track titles, set themes and the day and time go into the text.
 */
fun buildAiMixPrompt(material: AiMixMaterial, localNow: LocalDateTime, count: Int, ownCount: Int): AiMixPrompt {
    val own = ownCount.coerceIn(0, material.tracks.count { it.reusable })
    // The prompt is English whatever the phone's language is, hence the fixed locale.
    val weekdayTime = DateTimeFormatter.ofPattern(WEEKDAY_TIME_PATTERN, Locale.ENGLISH).format(localNow)
    val blocks = buildList {
        add(AiMixPromptText.TIME_LINE.replace("{weekday_time}", weekdayTime))
        add(sampleBlock(material.tracks, markOwn = own > 0))
        dislikeBlock(material.dislikedArtists)?.let(::add)
        recentBlock(material.recentMixes)?.let(::add)
        add(AiMixPromptText.BUILD_LINE.replace("{count}", count.toString()))
        add(AiMixPromptText.DIRECTION)
        add(AiMixPromptText.SELECTION_RULES + "\n" + ownRule(own))
        add(AiMixPromptText.FLOW_RULES)
        add(AiMixPromptText.OUTPUT_FORMAT)
    }
    return AiMixPrompt(system = AiMixPromptText.SYSTEM, user = blocks.joinToString("\n\n"))
}

internal fun sampleBlock(tracks: List<MaterialTrack>, markOwn: Boolean): String =
    tracks.joinToString("\n", prefix = AiMixPromptText.SAMPLE_HEADER + "\n") { track ->
        val mark = if (markOwn && track.reusable) AiMixPromptText.OWN_MARK else ""
        "- ${promptName(track.artist)} - ${promptName(track.title)}$mark"
    }

internal fun dislikeBlock(artists: List<String>): String? {
    val names = artists.map(::promptName).filter { it.isNotEmpty() }
    if (names.isEmpty()) return null
    return names.joinToString("\n", prefix = AiMixPromptText.DISLIKE_HEADER + "\n") { "- $it" }
}

/** A recent mix is described by at most this many artists; more adds tokens and no direction. */
internal const val RECENT_MIX_MAX_ARTISTS = 8

internal fun recentBlock(mixes: List<RecentAiMix>): String? {
    val lines = mixes.mapNotNull { mix ->
        val artists = mix.artists.map(::promptName).filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(RECENT_MIX_MAX_ARTISTS)
        val theme = mix.theme?.let(::promptName).orEmpty()
        if (artists.isEmpty() && theme.isEmpty()) return@mapNotNull null
        val label = theme.ifEmpty { AiMixPromptText.RECENT_NO_THEME }
        if (artists.isEmpty()) "- $label" else "- $label (${artists.joinToString(", ")})"
    }
    if (lines.isEmpty()) return null
    return lines.joinToString("\n", prefix = AiMixPromptText.RECENT_HEADER + "\n")
}

private fun ownRule(ownCount: Int): String =
    if (ownCount > 0) AiMixPromptText.OWN_RULE_SOME.replace("{own_count}", ownCount.toString())
    else AiMixPromptText.OWN_RULE_NONE

/**
 * A name as it is written into the prompt: on one line and bounded. A title or a theme is text
 * from outside (a tag, an earlier model answer), and a line break in it would let it pose as a
 * line of the prompt.
 */
internal fun promptName(raw: String): String = raw.replace(WHITESPACE, " ").trim().take(MAX_NAME_CHARS)
