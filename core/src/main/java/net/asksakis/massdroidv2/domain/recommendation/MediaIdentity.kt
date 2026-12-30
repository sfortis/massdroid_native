package net.asksakis.massdroidv2.domain.recommendation

import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.ArtistScore
import net.asksakis.massdroidv2.domain.repository.GenreScore
import java.text.Normalizer

/** How the uri of an item in the Music Assistant library starts; every other uri names its provider. */
internal const val LIBRARY_URI_PREFIX = "library://"

fun Artist.canonicalKey(): String? = MediaIdentity.canonicalArtistKey(itemId = itemId, uri = uri)
fun Album.canonicalKey(): String? = MediaIdentity.canonicalAlbumKey(itemId = itemId, uri = uri)
fun Track.canonicalKey(): String? = MediaIdentity.canonicalTrackKey(itemId = itemId, uri = uri)

/**
 * Whether this set of blocked artist keys covers [artistUri].
 *
 * The set holds canonical keys, so a provider URI has to be normalised before it can be
 * looked up. Five screens each wrote that normalisation out by hand, which is how the library
 * list and the repository ended up answering the same question two different ways.
 */
fun Set<String>.blocksArtist(artistUri: String?): Boolean {
    if (isEmpty() || artistUri == null) return false
    val key = MediaIdentity.canonicalArtistKey(uri = artistUri) ?: return false
    return key in this
}

@JvmName("artistScoresToMap")
fun List<ArtistScore>.toScoreMap(): Map<String, Double> = associate { it.artistUri to it.score }

/** Keyed by [genreKey], so a lookup with any spelling of the genre finds its score. */
@JvmName("genreScoresToMap")
fun List<GenreScore>.toScoreMap(): Map<String, Double> = associate { genreKey(it.genre) to it.score }

/**
 * The display and storage form of a genre name: trimmed and lowercased, with the
 * punctuation and spacing left as they are. Use it to show or store a name. Use
 * [genreKey] to decide whether two names are the same genre.
 */
fun normalizeGenre(genre: String): String = genre.trim().lowercase()

private val COMBINING_MARKS = Regex("\\p{M}+")
private val NON_KEY_CHARS = Regex("[^a-z0-9]")
private val NON_TEXT_CHARS = Regex("[^\\p{L}\\p{N}]+")
private const val ASCII_LIMIT = 128

/**
 * Identity of a genre: two names are the same genre exactly when their keys are equal.
 *
 * This mirrors the rule Music Assistant 2.10.5 uses to match genre names and aliases,
 * `create_safe_string(name, lowercase=True, replace_space=True)` in
 * music_assistant_models/helpers.py: lowercase and trim, transliterate to ASCII,
 * then drop every character outside [a-z0-9], spaces included. So "synth-pop",
 * "synthpop" and "synth pop" all share the key "synthpop", and the app merges
 * exactly what the server merges.
 *
 * It is needed because the plain lowercase form counted spellings separately
 * everywhere. On a real library on 2026-10-05, 518 genre names held only 508
 * distinct keys: synthpop had 926 track rows and 183 artist rows, synth-pop 193
 * and 123, synth pop 33 and 9, and the same split existed for post punk,
 * post rock, lo fi, darkwave, singer songwriter and four more. Genre Radio,
 * Smart Mix and Insights each saw three small genres where there was one.
 *
 * Transliteration is approximated by removing accents (Unicode NFD, then the
 * combining marks), which covers Latin script: "électro" and "electro" match.
 * Music Assistant's full anyascii step is not replicated: letters that do not
 * decompose (ø, æ, ß) are dropped rather than spelled out, and a name in a
 * non-Latin script has no ASCII letters left at all. When nothing is left, the
 * key falls back to [normalizeGenre] so such a genre still has an identity of
 * its own instead of colliding with every other one on an empty key.
 */
fun genreKey(name: String): String {
    val unaccented = lowercaseWithoutAccents(name.trim())
    return unaccented.replace(NON_KEY_CHARS, "").ifEmpty { normalizeGenre(name) }
}

/**
 * [value] in lowercase with its accents removed: "Björk" becomes "bjork".
 *
 * Plain ASCII has nothing to decompose, and most names are ASCII. This runs per track in the
 * mix builders, so the Normalizer is skipped there.
 */
private fun lowercaseWithoutAccents(value: String): String {
    val lowered = value.lowercase()
    if (lowered.all { it.code < ASCII_LIMIT }) return lowered
    return Normalizer.normalize(lowered, Normalizer.Form.NFD).replace(COMBINING_MARKS, "")
}

/** The names of [genres] with one entry per [genreKey], keeping the first spelling seen. */
fun distinctGenres(genres: Iterable<String>): List<String> = genres.distinctBy(::genreKey)

/**
 * The [names] a genre search for [query] finds: those whose [genreKey] contains the query's.
 * A search is a substring match as before, so "rock" still finds "post rock", but letter case,
 * spaces and hyphens no longer matter: "synth pop", "synth-pop" and "synthpop" find each other.
 */
fun genreNamesMatching(query: String, names: Iterable<String>): List<String> =
    genresMatching(query, names) { it }

/**
 * The [genres] a search for [query] finds by name, by the rule of [genreNamesMatching], in their
 * order. Only the name counts: the server's own genre search also reads each genre's aliases, so
 * "metal" brought back Funk, Punk, Rock and Trap through aliases such as "funk metal".
 */
fun <T> genresMatching(query: String, genres: Iterable<T>, nameOf: (T) -> String): List<T> {
    val queryKey = genreKey(query)
    if (queryKey.isEmpty()) return emptyList()
    return genres.filter { genreKey(nameOf(it)).contains(queryKey) }
}

/**
 * The spelling each genre is shown and stored under, keyed by [genreKey].
 *
 * [usesBySpelling] maps every spelling to how often the library uses it (rows in
 * `track_genres` plus `artist_genres`, or artists for provider genres). The most
 * used spelling wins, so the merge keeps the name most of the library already
 * carries. Ties go to the lexically smallest spelling, so the same input always
 * gives the same answer. Blank spellings are ignored.
 */
fun canonicalGenreSpellings(usesBySpelling: Map<String, Int>): Map<String, String> =
    usesBySpelling.entries
        .filter { it.key.isNotBlank() }
        .groupBy { genreKey(it.key) }
        .mapValues { (_, spellings) ->
            spellings.minWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }
            ).key
        }
/**
 * Identity of a recording by what it IS rather than by which uri serves it:
 * lead artist and title, lowercased with accents, punctuation and spacing flattened.
 *
 * Needed because the same recording legitimately exists under several uris. On a
 * real library, 5 of the 22 tracks the listener had explicitly disliked were also
 * stored under a second uri (once as `deezer://`, once as `library://`, or as two
 * releases of the same song), so a uri-keyed rejection let the other copy straight
 * back in. Music Assistant also resolves a requested track to a different version
 * of its own accord.
 *
 * Blank when neither part is usable, which callers must treat as "no identity" and
 * fall back to the uri rather than matching everything.
 */
fun trackIdentityKey(artist: String?, title: String?): String {
    val a = flattenTrackText(artist.orEmpty())
    val t = flattenTrackText(title.orEmpty())
    return if (a.isNotBlank() && t.isNotBlank()) "$a|$t" else ""
}

/**
 * Lowercases, removes accents and flattens punctuation and spacing, so "Sigur Rós" and
 * "sigur ros" or "Hoppipolla (Remastered)" and "hoppipolla remastered" compare equal.
 * Letters of every alphabet are kept. The shared primitive behind [trackIdentityKey] and
 * the artist bucket key.
 */
fun flattenTrackText(value: String): String =
    lowercaseWithoutAccents(value).replace(NON_TEXT_CHARS, " ").trim()

/**
 * The name of the first artist credited on [track], blank when it credits none.
 *
 * The comma split of the joined credits is only the fallback for tracks stored without the
 * name, because it cuts a name such as "Tyler, The Creator" in two.
 */
fun trackFirstArtistName(track: Track): String =
    track.primaryArtistName.ifBlank { track.artistNames.substringBefore(",") }.trim()

/** The name of the first artist of [album], by the rule of [trackFirstArtistName]. */
fun albumFirstArtistName(album: Album): String =
    album.artists.firstOrNull()?.name.orEmpty().ifBlank { album.artistNames.substringBefore(",") }.trim()

private val ARTIST_KEY_BRACKETS = Regex("\\(.*?\\)|\\[.*?]")

/**
 * Artist identity for blocking and de-duplication: case, accents, bracketed suffixes
 * and punctuation removed, so `Röyksopp (Live)` and `royksopp` are the same artist.
 *
 * Letters outside the Latin alphabet are kept. Only `[a-z0-9]` used to survive, which
 * turned the blocked "Étienne Daho" into "tienne daho" (never equal to the "Etienne
 * Daho" a provider sends) and a Greek or Cyrillic name into nothing at all.
 */
internal fun normalizeArtistKey(raw: String): String =
    Normalizer.normalize(raw.lowercase().replace(ARTIST_KEY_BRACKETS, " "), Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")
        .replace(NON_TEXT_CHARS, " ")
        .trim()

/**
 * Affinity of a set of genres against a (possibly log-domain) genre score map.
 *
 * BLL genre scores are an *activation* measure (how much / how recently a genre
 * was played), NOT a preference. A loved-but-binged genre can come out NEGATIVE
 * purely from `ln()` of a small activation sum; treating that as dislike is
 * wrong, so we clamp each genre to >= 0 here. Real dislikes (skips, blocks) are
 * handled on a separate channel via suppressed/blocked exclusion and are left
 * untouched.
 *
 * We average the strongest few genres instead of summing all of them, so an
 * over-tagged artist (e.g. 6 Spotify tags) does not out-score a precisely-tagged
 * one just by having more tags.
 *
 * [scoreMap] is keyed by [genreKey], as [toScoreMap] builds it.
 */
fun genreAffinity(
    genres: Iterable<String>,
    scoreMap: Map<String, Double>,
    topN: Int = GENRE_AFFINITY_TOP_N
): Double {
    // Track genres come from the server, the score map from the database, so the
    // two meet by key: a "synth-pop" track must score against "synthpop". Two
    // spellings on one track are one genre, so they count once.
    val positives = genres
        .map(::genreKey)
        .distinct()
        .mapNotNull { scoreMap[it] }
        .filter { it > 0.0 }
        .sortedDescending()
    if (positives.isEmpty()) return 0.0
    val top = positives.take(topN)
    return top.sum() / top.size
}

private const val GENRE_AFFINITY_TOP_N = 2

/**
 * The parts of a Music Assistant item uri, `provider://type/itemId`.
 *
 * It mirrors the server's own `parse_uri`: the item id is everything after the type, exactly as
 * it is. A filesystem provider's id is a path ("Pop/Album #1/01 What?.flac") and a radio station
 * of the builtin provider has its stream address as id, so slashes, "#" and "?" belong to it.
 */
data class MediaUri(val provider: String, val type: String, val itemId: String) {
    companion object {
        /** Null when [uri] is not a complete item uri. */
        fun parse(uri: String?): MediaUri? {
            val raw = uri?.trim().orEmpty()
            val provider = raw.substringBefore("://", "")
            val path = raw.substringAfter("://", "")
            val type = path.substringBefore('/', "")
            val itemId = path.substringAfter('/', "")
            return if (provider.isBlank() || type.isBlank() || itemId.isBlank()) null else MediaUri(provider, type, itemId)
        }
    }
}

object MediaIdentity {

    fun canonicalArtistKey(itemId: String? = null, uri: String? = null): String? =
        canonicalMediaKey(itemId = itemId, uri = uri)

    fun canonicalAlbumKey(itemId: String? = null, uri: String? = null): String? =
        canonicalMediaKey(itemId = itemId, uri = uri)

    fun canonicalTrackKey(itemId: String? = null, uri: String? = null): String? =
        canonicalMediaKey(itemId = itemId, uri = uri)

    fun artistKeyFromUri(uri: String?): String? = canonicalArtistKey(uri = uri)

    /**
     * The item's uri as Music Assistant wrote it (see [MediaUri]), else its id. Only an item whose
     * id is a web address differs, see [withoutAddressSecrets], so a key is not always a uri that
     * the server can play.
     */
    fun canonicalMediaKey(itemId: String? = null, uri: String? = null): String? {
        val raw = uri?.trim().orEmpty()
        if (raw.isNotEmpty()) return withoutAddressSecrets(raw)

        val direct = itemId?.trim().orEmpty()
        return addressWithoutSecrets(direct, scheme = WEB_ADDRESS.find(direct)?.value).ifEmpty { null }
    }

    // The addresses Music Assistant takes as an item id (BUILTIN_URL_SCHEMES in its helpers/uri.py).
    private const val ADDRESS_SCHEME = "(?:https?|rtsp|rtmp)://"
    private val WEB_ADDRESS = Regex("^$ADDRESS_SCHEME", RegexOption.IGNORE_CASE)
    // The app's own server is logged as ws or wss. The blanks are named one by one: on Android \s
    // also takes U+00A0, which a letter like "à" becomes in a log read byte by byte, and the match
    // would end inside a login.
    internal val ADDRESS_IN_TEXT = Regex("((?:https?|wss?|rtsp|rtmp)://)[^ \\t\\r\\n\"<>]+", RegexOption.IGNORE_CASE)
    private val WEB_ADDRESS_ITEM = Regex("^[^:/]+://[^/]+/$ADDRESS_SCHEME", RegexOption.IGNORE_CASE)

    /**
     * The key of a radio station or a stream added by its address, `builtin://radio/https://...`.
     * Such an address can carry a password or an access token, and keys are stored in a database
     * that Android backs up. The login is left out, and the query is replaced by a hash, which
     * still tells two stations of one host apart. Any other uri, and a key made here, is unchanged.
     */
    private fun withoutAddressSecrets(uri: String): String =
        addressWithoutSecrets(uri, scheme = WEB_ADDRESS_ITEM.find(uri)?.value)

    /**
     * [text] for a log or a message: every web address in it loses its login and its query. An
     * apostrophe belongs to the address, because a password or a query may hold one.
     */
    fun withoutAddressLogins(text: String): String =
        ADDRESS_IN_TEXT.replace(text) { addressWithoutSecrets(it.value, scheme = it.groupValues[1]) }

    /** [text] unchanged without a [scheme], which is all of it up to the host of the address. */
    private fun addressWithoutSecrets(text: String, scheme: String?): String {
        if (scheme == null) return text
        val address = text.substring(scheme.length)
        val location = address.substringBefore('?')
        val query = address.substringAfter('?', "")
        val host = location.substringBefore('/').substringAfterLast('@')
        // A relay takes the address of another stream as its path, with a login of its own.
        val path = withoutAddressLogins(location.substring(location.substringBefore('/').length))
        val queryMark = if (query.isEmpty()) "" else "#" + Integer.toHexString(query.hashCode())
        return scheme + host + path + queryMark
    }
}
