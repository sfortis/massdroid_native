package net.asksakis.massdroidv2.domain.recommendation

import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.SeedTrack

// The artist cooldown window is 8 mixes long (RECENT_ARTIST_HISTORY_DEPTH), so
// it lasts longer, but the penalty counts at most 4 appearances. That keeps its
// strength at the maximum it had while the window was 4 mixes long: without the
// cap a core artist who appears in every mix lost twice as much.
private const val RECENT_ARTIST_PENALTY_MAX_COUNT = 4
private const val LIBRARY_ARTIST_URI_PREFIX = "library://"

// Marks a library artist's name key in the artist cooldown (see artistCooldownKeys).
// It contains no "://", so it cannot be read as a URI key.
private const val LIBRARY_ARTIST_NAME_PREFIX = "library-name:"

/**
 * The cooldown penalty for an artist who appeared in [count] of the recent mixes:
 * [perMix] for each appearance, counting at most [RECENT_ARTIST_PENALTY_MAX_COUNT].
 * Used by both the seed-track engine and the genre engine.
 */
internal fun recentArtistPenalty(count: Int, perMix: Double): Double =
    count.coerceIn(0, RECENT_ARTIST_PENALTY_MAX_COUNT) * perMix

/**
 * The keys an artist is recorded under in the artist cooldown: the canonical
 * artist key (a URI such as library://artist/59) and the lowercased name, each
 * when present. A library artist's name is recorded with
 * [LIBRARY_ARTIST_NAME_PREFIX], every other artist's name as it is.
 *
 * The name key is there because a URI key alone misses the same artist under
 * another provider (deezer:// in a delivered mix, library:// in the play
 * history). The prefix keeps two library artists of the same name apart:
 * Music Assistant merges all providers of one artist into one library item, so
 * two library ids are two different artists. See [artistCooldownLookupKeys].
 */
internal fun artistCooldownKeys(itemId: String?, uri: String?, name: String?): Set<String> {
    val uriKey = MediaIdentity.canonicalArtistKey(itemId, uri)
    val nameKey = cooldownNameKey(name) ?: return setOfNotNull(uriKey)
    val recordedName = if (isLibraryArtistKey(uriKey)) LIBRARY_ARTIST_NAME_PREFIX + nameKey else nameKey
    return setOfNotNull(uriKey, recordedName)
}

/**
 * The keys to look an artist up by in the artist cooldown. A library artist
 * matches its own URI and the plain name of a provider artist, but not the
 * name of another library artist. Any other artist matches its URI and both
 * forms of its name, so a provider artist still finds the library artist of
 * the same name.
 *
 * A window written before the prefix existed holds a library artist's name in
 * the plain form. It still matches, and it leaves the cooldown after
 * RECENT_ARTIST_HISTORY_DEPTH mixes.
 */
internal fun artistCooldownLookupKeys(itemId: String?, uri: String?, name: String?): Set<String> {
    val uriKey = MediaIdentity.canonicalArtistKey(itemId, uri)
    val nameKey = cooldownNameKey(name) ?: return setOfNotNull(uriKey)
    return if (isLibraryArtistKey(uriKey)) {
        setOfNotNull(uriKey, nameKey)
    } else {
        setOfNotNull(uriKey, nameKey, LIBRARY_ARTIST_NAME_PREFIX + nameKey)
    }
}

/** [artistCooldownKeys] of a track's first artist. */
internal fun trackArtistCooldownKeys(track: Track): Set<String> =
    artistCooldownKeys(track.artistItemId, track.artistUri, trackFirstArtistName(track))

/** [artistCooldownLookupKeys] of a track's first artist. */
internal fun trackArtistCooldownLookupKeys(track: Track): Set<String> =
    artistCooldownLookupKeys(track.artistItemId, track.artistUri, trackFirstArtistName(track))

private fun cooldownNameKey(name: String?): String? = name?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

private fun isLibraryArtistKey(uriKey: String?): Boolean = uriKey?.startsWith(LIBRARY_ARTIST_URI_PREFIX) == true

/**
 * Orders loved tracks so that artists from fewer of the recent mixes ([windows]) come first.
 * The sort is stable, so tracks whose artists share a count keep the order they came in.
 */
internal fun lovedByArtistCooldown(rows: List<SeedTrack>, windows: List<Set<String>>): List<SeedTrack> =
    if (windows.isEmpty()) {
        rows
    } else {
        rows.sortedBy { recentArtistCount(trackArtistCooldownLookupKeys(lovedInjectionTrack(it)), windows) }
    }

/**
 * How many of the recent mixes an artist appeared in: the [windows] (one key
 * set per mix) that hold any of its [lookupKeys]. Counting per window counts
 * an artist once per mix, whichever of its keys that mix recorded.
 */
internal fun recentArtistCount(lookupKeys: Set<String>, windows: List<Set<String>>): Int =
    windows.count { window -> lookupKeys.any { it in window } }
