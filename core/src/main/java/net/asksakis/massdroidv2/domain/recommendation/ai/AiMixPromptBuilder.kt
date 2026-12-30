package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class AiMixPrompt(val system: String, val user: String)

/** A name longer than this is cut: no real artist or title needs more, and the prompt stays bounded. */
private const val MAX_NAME_CHARS = 120

/**
 * Every kind of white space, line and paragraph separators included. Spelled out, because `\s`
 * covers only ASCII on the JVM and all of Unicode on Android.
 */
private val WHITESPACE = Regex("""[\s\p{Z}\u0085]+""")

/**
 * Control and format characters: direction controls, tag characters, zero-width spaces, which
 * can make a name read differently from what it holds or carry text no reader sees. The
 * joiners (U+200C, U+200D) stay: they are part of the spelling of Persian and Indic titles, and
 * the server compares titles with them.
 */
private val INVISIBLE = Regex("""[\p{Cc}\p{Cf}&&[^\u200C\u200D]]""")
private const val WEEKDAY_TIME_PATTERN = "EEEE, HH:mm"
private const val DATE_PATTERN = "EEEE yyyy-MM-dd"

/**
 * Builds the prompt of a new mix. [count] is the number of tracks asked for, and [ownCount] how
 * many of the listener's own reusable tracks the mix may contain; it is capped at the number of
 * reusable tracks the material holds. [localNow] is the listener's wall clock.
 *
 * With [described], the listener's request for this one mix, the request replaces the direction
 * and the selection rules: no own track is marked or asked for, and the recent block lists
 * tracks. Pass the text through [sanitizeMixRequest] first. [nowPlaying] is named only there,
 * for a request such as "more like this".
 *
 * Only artist names, track titles, set themes, the request and the day and time go into the text.
 */
fun buildAiMixPrompt(
    material: AiMixMaterial,
    localNow: LocalDateTime,
    count: Int,
    ownCount: Int,
    described: String? = null,
    nowPlaying: Track? = null,
): AiMixPrompt {
    val own = if (described != null) 0 else ownCount.coerceIn(0, material.tracks.count { it.reusable })
    // The prompt is English whatever the phone's language is, hence the fixed locale.
    val weekdayTime = DateTimeFormatter.ofPattern(WEEKDAY_TIME_PATTERN, Locale.ENGLISH).format(localNow)
    val blocks = buildList {
        add(AiMixPromptText.TIME_LINE.replace("{weekday_time}", weekdayTime))
        if (described != null && nowPlaying != null) add(nowPlayingLine(nowPlaying))
        // A described mix may be built with no history at all.
        if (material.tracks.isNotEmpty()) add(sampleBlock(material.tracks, markOwn = own > 0))
        dislikeBlock(material.dislikedArtists)?.let(::add)
        (if (described != null) recentTracksBlock(material.recentMixes) else recentBlock(material.recentMixes))?.let(::add)
        add(AiMixPromptText.BUILD_LINE.replace("{count}", count.toString()))
        if (described != null) {
            add(describedRules(count, described))
        } else {
            add(AiMixPromptText.DIRECTION)
            add(AiMixPromptText.SELECTION_RULES + "\n" + ownRule(own))
        }
        add(AiMixPromptText.FLOW_RULES)
        add(AiMixPromptText.OUTPUT_FORMAT)
    }
    return AiMixPrompt(system = AiMixPromptText.SYSTEM, user = blocks.joinToString("\n\n"))
}

private fun nowPlayingLine(track: Track): String =
    AiMixPromptText.NOW_PLAYING.replace("{track}", "${promptName(trackFirstArtistName(track))} - ${promptName(track.name)}")

/** The request goes in last, so nothing in it is taken for a placeholder. */
private fun describedRules(count: Int, request: String): String = AiMixPromptText.DESCRIBED
    .replace("{count}", count.toString())
    .replace("{max_per_artist}", DESCRIBED_MAX_PER_ARTIST.toString())
    .replace("{max_tracks}", AiMixGenerator.MAX_MIX_LENGTH.toString())
    .replace("{request}", request)

/** What the system prompt says about the lookups in the listener's own music. */
internal fun toolsRule(today: LocalDate): String = AiMixPromptText.TOOLS_RULE
    .replace("{date}", DateTimeFormatter.ofPattern(DATE_PATTERN, Locale.ENGLISH).format(today))
    .replace("{max_per_artist}", DESCRIBED_MAX_PER_ARTIST.toString())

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
    // A described mix followed one request, so its theme is no direction for the next plain mix to avoid.
    val lines = mixes.filterNot { it.described }.mapNotNull { mix ->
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

/** The most tracks of recent mixes a prompt lists. Five mixes of the usual length stay below it. */
private const val MAX_RECENT_TRACKS = 100

/** The tracks of the newest [MATERIAL_RECENT_MIXES] recent mixes, each once, for a described mix. */
internal fun recentTracksBlock(mixes: List<RecentAiMix>): String? {
    val lines = mixes.take(MATERIAL_RECENT_MIXES).flatMap { it.tracks }.map(::promptName).filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        .take(MAX_RECENT_TRACKS)
    if (lines.isEmpty()) return null
    return lines.joinToString("\n", prefix = AiMixPromptText.RECENT_TRACKS_HEADER + "\n") { "- $it" }
}

/** The longest request a listener may type for a described mix. */
const val MAX_MIX_REQUEST_CHARS = 300

/** Double quotes of every kind, and the backslash that could escape one. */
private val REQUEST_QUOTES = Regex("""["\u201C\u201D\u201E\u201F\u00AB\u00BB\u2039\u203A\uFF02\\]""")

/**
 * A described-mix request as it goes between the quotes of the prompt: on one line, without any
 * double quote or backslash, and at most [MAX_MIX_REQUEST_CHARS] long. A request therefore
 * cannot end the quoted text and continue as an instruction of the prompt.
 */
fun sanitizeMixRequest(raw: String): String = cutText(oneLine(raw.replace(REQUEST_QUOTES, " ")), MAX_MIX_REQUEST_CHARS)

/** [raw] on one line: white space of every kind made one space, control and format characters other than the joiners removed. */
internal fun oneLine(raw: String): String = raw.replace(WHITESPACE, " ").replace(INVISIBLE, "").replace(WHITESPACE, " ").trim()

/** [text] cut to at most [max] characters, never in the middle of a character outside the basic plane. */
fun cutWhole(text: String, max: Int): String {
    if (text.length <= max) return text
    val end = if (max > 0 && Character.isHighSurrogate(text[max - 1])) max - 1 else max
    return text.substring(0, end)
}

/** [cutWhole], trimmed. */
internal fun cutText(text: String, max: Int): String = cutWhole(text, max).trim()

private fun ownRule(ownCount: Int): String =
    if (ownCount > 0) AiMixPromptText.OWN_RULE_SOME.replace("{own_count}", ownCount.toString())
    else AiMixPromptText.OWN_RULE_NONE

/**
 * A name as it is written into the prompt: on one line and bounded. A title or a theme is text
 * from outside (a tag, an earlier model answer), and a line break in it would let it pose as a
 * line of the prompt.
 */
internal fun promptName(raw: String): String = cutText(oneLine(raw), MAX_NAME_CHARS)
