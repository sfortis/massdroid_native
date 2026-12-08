package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.domain.recommendation.flattenTrackText
import net.asksakis.massdroidv2.domain.recommendation.normalizeArtistKey
import java.text.Normalizer

/**
 * Notes in a title that do not make it another recording. The prompt asks the model for the plain
 * title, and providers label the plain version in these ways. Every other note (Live, Remix,
 * Acoustic, Instrumental, Dub, Radio Edit, an edit by name) names a different track and is kept.
 *
 * [bracketedOnly] notes count only inside brackets: "(with X)" credits a guest, while a title
 * may end in "- With You".
 */
internal enum class SameRecordingNote(pattern: String, val bracketedOnly: Boolean = false) {
    FEATURING("""(feat\.?|ft\.?|featuring)\s+.+"""),
    WITH("""with\s+.+""", bracketedOnly = true),
    REMASTER("""(\d{4}\s+)?(digital\s+)?remaster(ed)?(\s+\d{4})?(\s+version)?"""),
    ORIGINAL_MIX("""original mix"""),
    ALBUM_VERSION("""album version"""),
    SINGLE_VERSION("""single version""");

    private val regex = Regex(pattern, RegexOption.IGNORE_CASE)

    fun matches(note: String): Boolean = regex.matches(note.trim())
}

private val BRACKETED_NOTE = Regex("""[(\[]([^()\[\]]*)[)\]]""")
private val DASH_NOTE = Regex("""\s+-\s+([^-]+)$""")
private val TRAILING_FEATURING = Regex("""\s+(feat\.?|ft\.?|featuring)\s+.+$""", RegexOption.IGNORE_CASE)
private val AND_SIGNS = Regex("""\s*[&+]\s*""")
private val COMBINING_MARKS = Regex("""\p{M}+""")

private fun isSameRecordingNote(note: String, bracketed: Boolean) =
    SameRecordingNote.entries.any { (bracketed || !it.bracketedOnly) && it.matches(note) }

/** The title as written, flattened for comparison. */
internal fun exactTitleKey(title: String): String = flattenTrackText(title).trim()

/** The title without its [SameRecordingNote] notes, flattened for comparison. */
internal fun plainTitleKey(title: String): String {
    var text = BRACKETED_NOTE.replace(title) { if (isSameRecordingNote(it.groupValues[1], bracketed = true)) " " else it.value }
    while (true) {
        val note = DASH_NOTE.find(text) ?: break
        if (!isSameRecordingNote(note.groupValues[1], bracketed = false)) break
        text = text.removeRange(note.range)
    }
    text = TRAILING_FEATURING.replace(text, "")
    return flattenTrackText(text).trim()
}

/**
 * A name as the match compares it: without accents, and with "&" and "+" read as "and". The
 * model and the providers differ in both ("Hoppipolla" and "Hoppípolla", "Florence and the
 * Machine" and "Florence + The Machine"). It is used for the comparison only, never for a key
 * that is stored.
 */
private fun comparable(name: String): String =
    Normalizer.normalize(name.replace(AND_SIGNS, " and "), Normalizer.Form.NFD).replace(COMBINING_MARKS, "")

/** A search result reduced to what the match needs. */
internal data class MatchCandidate<T>(val item: T, val title: String, val artists: List<String>)

/**
 * The search result that is the track the model named, or null. The artist must be one of the
 * credited artists. A result with exactly the asked title wins over one that differs only by a
 * [SameRecordingNote], and within a pass the server's order decides.
 */
internal fun <T> matchPick(artist: String, title: String, candidates: List<MatchCandidate<T>>): T? {
    val artistKey = normalizeArtistKey(comparable(artist))
    val exact = exactTitleKey(comparable(title))
    val plain = plainTitleKey(comparable(title))
    if (artistKey.isEmpty() || plain.isEmpty()) return null
    val byArtist = candidates.filter { c -> c.artists.any { normalizeArtistKey(comparable(it)) == artistKey } }
    return (byArtist.firstOrNull { exactTitleKey(comparable(it.title)) == exact }
        ?: byArtist.firstOrNull { plainTitleKey(comparable(it.title)) == plain })?.item
}
