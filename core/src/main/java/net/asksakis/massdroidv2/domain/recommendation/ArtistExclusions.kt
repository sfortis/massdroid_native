package net.asksakis.massdroidv2.domain.recommendation

import kotlinx.coroutines.flow.first
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository

/** How far back the listening signals of an artist count. */
const val ARTIST_SIGNAL_LOOKBACK_DAYS = 120

/**
 * The artists left out of Discover, the mixes and the generated queues: the [blocked] ones,
 * always, and the [suppressed] ones, which the app learned the listener skips, only while
 * Smart Listening is on.
 */
class ArtistExclusions(val blocked: BlockedArtists, blockedUris: Set<String>, suppressed: Set<String>) {

    /** The stored uris of every excluded artist. */
    val uris: Set<String> = blockedUris + suppressed

    /** Whether [artist] is excluded, by uri or, for a blocked artist, by name under any provider. */
    fun excludes(artist: Artist): Boolean =
        artist.uri in uris || artist.canonicalKey() in uris || blocked.blocksArtist(artist.uri, artist.name)

    companion object {
        val NONE = ArtistExclusions(BlockedArtists.NONE, emptySet(), emptySet())
    }
}

/** The one place that decides which artists are excluded; see [ArtistExclusions]. */
internal suspend fun SmartListeningRepository.artistExclusions(settings: SettingsRepository): ArtistExclusions {
    val blockedInfos = getBlockedArtists()
    val blockedUris = blockedInfos.mapTo(HashSet()) { it.artistUri }
    return ArtistExclusions(
        blocked = BlockedArtists(
            uris = blockedUris,
            names = blockedInfos.mapNotNull { it.artistName?.takeIf(String::isNotBlank) }
        ),
        blockedUris = blockedUris,
        suppressed = suppressedArtistUris(settings)
    )
}

/** The learned part of the exclusions: empty while Smart Listening is off. */
internal suspend fun SmartListeningRepository.suppressedArtistUris(settings: SettingsRepository): Set<String> =
    if (settings.smartListeningEnabled.first()) {
        getSuppressedArtistUris(days = ARTIST_SIGNAL_LOOKBACK_DAYS)
    } else {
        emptySet()
    }
