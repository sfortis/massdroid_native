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
 * may end in "- With You", and "(Original)" labels the plain version, while "- Original" may be
 * the end of a title.
 */
internal enum class SameRecordingNote(pattern: String, val bracketedOnly: Boolean = false) {
    FEATURING("""(feat\.?|ft\.?|featuring)\s+.+"""),
    WITH("""with\s+.+""", bracketedOnly = true),
    REMASTER("""(\d{4}\s+)?(digital\s+)?remaster(ed)?(\s+\d{4})?(\s+(version|edition))?"""),
    ORIGINAL_MIX("""original mix"""),
    ORIGINAL("""original(\s+version)?""", bracketedOnly = true),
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

/**
 * Whether [note] leaves the recording the same. A guest note ("with X") that also names another
 * recording ("with the London Symphony Orchestra") does not.
 */
private fun isSameRecordingNote(note: String, bracketed: Boolean) =
    SameRecordingNote.entries.any {
        (bracketed || !it.bracketedOnly) && it.matches(note) &&
            (it != SameRecordingNote.WITH || !OTHER_RECORDING_WORDS.containsMatchIn(note))
    }

/**
 * Words that mark another recording inside a bracketed note. The list applies only when a search
 * result carries a bracket and the model's title has none ("Boys" against "Boys (Summertime
 * Love)"): a bracket that holds none of these words and is not a [SameRecordingNote] is read as
 * a subtitle of the same song. A bracket that holds only a year or other digits, or a part
 * number, is another recording or another song too ([DIGITS_ONLY_NOTE], [PART_NOTE]).
 * "remastered" is listed for the remaster notes [SameRecordingNote.REMASTER] does not take, such
 * as "Remastered Live".
 *
 * Notes are compared without accents, so the Greek stem is written without them. The word
 * boundaries are spelled out, because `\b` reads letters differently on the JVM and on Android.
 * Entries that end in `\p{L}*` are stems and take every ending ("Remixed", "Reworked", "Ζωντανά").
 */
private val OTHER_RECORDING_WORDS = Regex(
    """(?<![\p{L}\p{N}])(live|remix\p{L}*|rmx|mix|mixed|edit|edited|version|versao|versione|acoustic|unplugged|""" +
        """instrumental|demo|cover|karaoke|reprise|remake|rework\p{L}*|dub|extended|radio|club|sessions?|take|""" +
        """outtakes?|rehearsal|orchestral|orchestra|symphonic|piano|a\s+cappella|acapella|re-?recorded|mono|stereo|""" +
        """bonus|arr|arranged|medley|intro|outro|interlude|skit|sped\s+up|slowed|nightcore|8d|remastered|vivo|""" +
        """directo|concert|espanol|vip|bootleg|alternat\p{L}*|performed|ζωνταν\p{L}*|ορχηστρικ\p{L}*|διασκευ\p{L}*)""" +
        """(?![\p{L}\p{N}])""",
    RegexOption.IGNORE_CASE,
)
private val DIGITS_ONLY_NOTE = Regex("""[\d\s./-]+""")


/**
 * The title with its bracketed subtitles removed, flattened like [plainTitleKey], or null when it
 * has no subtitle or one of its notes marks another recording. [SameRecordingNote] notes are
 * removed as in [plainTitleKey].
 */
private fun subtitleFreeKey(title: String): String? {
    var subtitled = false
    for (note in BRACKETED_NOTE.findAll(title).map { it.groupValues[1] }) {
        when {
            isSameRecordingNote(note, bracketed = true) -> Unit
            note.isBlank() || DIGITS_ONLY_NOTE.matches(note) || PART_NOTE.containsMatchIn(note) ||
                OTHER_RECORDING_WORDS.containsMatchIn(note) -> return null
            else -> subtitled = true
        }
    }
    if (!subtitled) return null
    return plainTitleKey(BRACKETED_NOTE.replace(title, " ")).takeIf { it.isNotEmpty() }
}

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
internal fun comparable(name: String): String =
    Normalizer.normalize(name.replace(AND_SIGNS, " and "), Normalizer.Form.NFD).replace(COMBINING_MARKS, "")

private val PART_WORDS = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten")
private val PART_ROMAN = listOf("i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x")

/**
 * A part number in a note, plurals included ("Part 1", "Pts. 1-5", "Parts I-V"). The singular
 * forms reach the note already unified by [unifyPartNumber].
 */
private val PART_NOTE = Regex(
    """(?<![\p{L}\p{N}])(?:parts?|pts?)(?:\.\s*|\s+)(?:\d+|[ivx]+(?!\p{L})|${PART_WORDS.joinToString("|")})(?!\p{L})""",
    RegexOption.IGNORE_CASE,
)
private val PART_NUMBER = Regex(
    """\b(?:part|pt)\b\.?\s*(\d+|${(PART_WORDS + PART_ROMAN).sortedByDescending { it.length }.joinToString("|")})\b""",
    RegexOption.IGNORE_CASE,
)
private val PART_LEFTOVER = Regex("""\(\s*\)|\[\s*]|[\s,:-]+$""")

/**
 * The title with its part number in one form, so "Part One", "Part 1", "Pt. 1", "pt 1" and
 * "Pt. I" compare equal. Words and roman numerals are read from one to ten. The number itself is
 * kept, so "Part 1" never equals "Part 2" or "Part 11".
 */
internal fun unifyPartNumber(title: String): String = PART_NUMBER.replace(title) { "part ${partNumber(it.groupValues[1])}" }

private fun partNumber(text: String): String {
    val lower = text.lowercase()
    val word = PART_WORDS.indexOf(lower)
    val roman = PART_ROMAN.indexOf(lower)
    return when {
        word >= 0 -> (word + 1).toString()
        roman >= 0 -> (roman + 1).toString()
        else -> lower.trimStart('0').ifEmpty { "0" }
    }
}

/**
 * The title without its part number, or null when it has none or nothing else is left. A search
 * for "Sleepwalker Part One" finds nothing on a provider that lists "Sleepwalker Pt. 1", while a
 * search for "Sleepwalker" returns it. It is used for a search query only: the match still
 * compares the full title.
 */
internal fun titleWithoutPartNumber(title: String): String? {
    if (!PART_NUMBER.containsMatchIn(title)) return null
    val stripped = PART_LEFTOVER.replace(PART_NUMBER.replace(title, " "), " ").replace(Regex("""\s+"""), " ").trim()
    return stripped.takeIf { flattenTrackText(it).isNotEmpty() }
}

/**
 * A leading "The" followed by more words. Providers and the model differ on it ("The Honeymoon
 * Song" and "Honeymoon Song"). Only this article, and only at the start, is ignored.
 */
private val LEADING_THE = Regex("""^\s*the\s+(?=\S)""", RegexOption.IGNORE_CASE)

/** A title as the match compares it: [comparable], without a leading "The", with the part number in one form. */
private fun comparableTitle(title: String): String = unifyPartNumber(comparable(title).replace(LEADING_THE, ""))

/**
 * The title a provider's track is matched by: [name] with its [version] note in brackets, unless
 * a bracketed or dash note of the name already is that note. A version word inside the title
 * itself ("Alive", "Live and Let Die") does not count.
 */
internal fun titleWithVersion(name: String, version: String?): String {
    if (version.isNullOrBlank()) return name
    val wanted = exactTitleKey(comparable(version))
    val notes = BRACKETED_NOTE.findAll(name).map { it.groupValues[1] } + listOfNotNull(DASH_NOTE.find(name)?.groupValues?.get(1))
    return if (notes.any { exactTitleKey(comparable(it)) == wanted }) name else "$name ($version)"
}

/** Whether two titles are the same title to the match: they differ at most by accents, a leading "The" or the form of a part number. */
internal fun isSameTitle(a: String, b: String): Boolean = exactTitleKey(comparableTitle(a)) == exactTitleKey(comparableTitle(b))

/**
 * A search result reduced to what the match needs. [artists] are every name the result may be
 * matched by; [leadArtists] are the names of its first credited artist.
 */
internal data class MatchCandidate<T>(
    val item: T,
    val title: String,
    val artists: List<String>,
    val leadArtists: List<String> = artists.take(1),
)

/**
 * The search result that is the track the model named, or null. The artist must be one of the
 * credited artists. A result whose first credited artist is the asked one wins over a result
 * that credits the artist further down, which is often a cover. Within each of the two, a
 * result with exactly the asked title wins over one that differs only by a [SameRecordingNote],
 * and that one wins over a result with a bracketed subtitle ([OTHER_RECORDING_WORDS]). Within a
 * pass the server's order decides.
 */
internal fun <T> matchPick(artist: String, title: String, candidates: List<MatchCandidate<T>>): T? {
    val artistKey = normalizeArtistKey(comparable(artist))
    val exact = exactTitleKey(comparableTitle(title))
    val plain = plainTitleKey(comparableTitle(title))
    if (artistKey.isEmpty() || plain.isEmpty()) return null
    fun List<String>.credits() = any { normalizeArtistKey(comparable(it)) == artistKey }
    val byLead = candidates.filter { it.leadArtists.credits() }
    val byArtist = candidates.filter { it.artists.credits() }
    // A result with a subtitle is considered only when the model's title has no bracket of its own.
    val subtitlesAllowed = !BRACKETED_NOTE.containsMatchIn(title)
    for (pool in listOf(byLead, byArtist)) {
        val found = pool.firstOrNull { exactTitleKey(comparableTitle(it.title)) == exact }
            ?: pool.firstOrNull { plainTitleKey(comparableTitle(it.title)) == plain }
            ?: pool.takeIf { subtitlesAllowed }?.firstOrNull { subtitleFreeKey(comparableTitle(it.title)) == plain }
        if (found != null) return found.item
    }
    return null
}

/**
 * The search result whose lead artist is the asked artist spelled slightly differently
 * ("Costas" and "Kostas", "Mariana" and "Marianna"), with exactly the asked title, or null. It
 * is the last resort, for the results of every search of a pick together, because a name one
 * letter away may be another act ("Europe" and "Europa"): it runs only when [matchPick] found
 * nothing in any of them.
 */
internal fun <T> matchArtistSpelling(artist: String, title: String, candidates: List<MatchCandidate<T>>): T? {
    val artistKey = normalizeArtistKey(comparable(artist))
    val exact = exactTitleKey(comparableTitle(title))
    if (artistKey.isEmpty() || exact.isEmpty()) return null
    return candidates.firstOrNull { c ->
        exactTitleKey(comparableTitle(c.title)) == exact &&
            c.leadArtists.any { isArtistSpelling(artistKey, normalizeArtistKey(comparable(it))) }
    }?.item
}

/**
 * The search result whose title is the asked [title] with other word breaks ("guddobai" and
 * "Guddo Bai"), under the artist rule of [matchPick], or null. It is meant only for a title the
 * model gave as a transliteration, which has no fixed word breaks. In an original title the
 * breaks tell words apart ("Nowhere" and "Now Here"), so it must not be used there.
 */
internal fun <T> matchSpacedTitle(artist: String, title: String, candidates: List<MatchCandidate<T>>): T? {
    val artistKey = artistNameKey(artist)
    val key = spacelessTitleKey(title)
    if (artistKey.isEmpty() || key.isEmpty()) return null
    fun List<String>.credits() = any { artistNameKey(it) == artistKey }
    return (candidates.filter { it.leadArtists.credits() } + candidates.filter { it.artists.credits() })
        .firstOrNull { spacelessTitleKey(it.title) == key }?.item
}

private fun spacelessTitleKey(title: String): String = plainTitleKey(comparableTitle(title)).replace(" ", "")

/** An artist name as the matcher compares it: accents removed, "&" read as "and", flattened. */
internal fun artistNameKey(name: String): String = normalizeArtistKey(comparable(name))

/**
 * Whether a provider's title, with its version note ([titleWithVersion]), names another
 * recording than the plain track: a note that holds a word of [OTHER_RECORDING_WORDS] and is not
 * a [SameRecordingNote]. "Song (Live)" and "Song - Radio Edit" do, "Song (2011 Remaster)" and
 * "Live and Let Die" do not.
 */
internal fun isOtherRecordingTitle(title: String): Boolean {
    val text = comparableTitle(title)
    fun names(note: String, bracketed: Boolean) =
        !isSameRecordingNote(note, bracketed) && OTHER_RECORDING_WORDS.containsMatchIn(note)
    if (BRACKETED_NOTE.findAll(text).any { names(it.groupValues[1], bracketed = true) }) return true
    // Trailing same-recording notes are passed over, so "Song - Live - 2011 Remaster" is still live.
    var rest = BRACKETED_NOTE.replace(text, " ").trim()
    while (true) {
        val dash = DASH_NOTE.find(rest) ?: return false
        val note = dash.groupValues[1]
        if (!isSameRecordingNote(note, bracketed = false)) return OTHER_RECORDING_WORDS.containsMatchIn(note)
        rest = rest.removeRange(dash.range).trim()
    }
}

/** Keys shorter than this are compared exactly: one letter makes another name ("Yello", "Yellow"). */
private const val MIN_SPELLING_KEY = 6

/** Keys this long or longer may differ by two letters, shorter ones by one. */
private const val LONG_SPELLING_KEY = 12

private val DOUBLED_LETTER = Regex("""(\p{L})\1+""")
private val LEADING_THE_KEY = Regex("""^the\s+""")

/** An artist key with a leading "the" and the spaces removed, which no spelling difference is counted in. */
private fun spellingLetters(key: String): String = key.replace(LEADING_THE_KEY, "").replace(" ", "")

/**
 * Whether two artist keys are one name spelled two ways. Lengths are counted without a leading
 * "the" and without spaces. A doubled letter counts as one ("Marianna", "Mariana"); when only
 * one of the names doubles a letter, no other letter may differ. Otherwise the names must have the same length and may differ in
 * letters only: one letter for names of six to eleven letters, two for longer ones, none below
 * six ("The Cars", "The Cats"). A letter added or dropped makes another name ("Blondie",
 * "Blonde"), and so does a digit ("Maroon 5", "Maroon 6").
 */
internal fun isArtistSpelling(a: String, b: String): Boolean {
    if (a == b) return a.isNotEmpty()
    val plainA = spellingLetters(a)
    val plainB = spellingLetters(b)
    val x = plainA.replace(DOUBLED_LETTER, "$1")
    val y = plainB.replace(DOUBLED_LETTER, "$1")
    val shorter = minOf(x.length, y.length)
    if (shorter < MIN_SPELLING_KEY || x.length != y.length) return false
    // A doubled letter on one side only is the difference; the same double on both sides is none.
    val doubledDiffers = plainA.length - x.length != plainB.length - y.length
    val allowed = when {
        doubledDiffers -> 0
        shorter >= LONG_SPELLING_KEY -> 2
        else -> 1
    }
    var differences = 0
    for (i in x.indices) {
        if (x[i] == y[i]) continue
        if (x[i].isDigit() || y[i].isDigit()) return false
        if (++differences > allowed) return false
    }
    return true
}
