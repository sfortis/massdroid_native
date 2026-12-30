package net.asksakis.massdroidv2.domain.feedback

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The like on the playing track. Shared by the phone and the TV player, so both save the same
 * favorite on Music Assistant and give Smart Listening the same signal.
 */
@Singleton
class TrackLiker @Inject constructor(
    private val smartListeningRepository: SmartListeningRepository,
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
) {

    /**
     * Likes [track], or takes the like back. The heart changes at once and goes back when
     * saving fails, unless another track plays by then. Throws what went wrong. Leaving the
     * player right after the press does not stop it half way.
     */
    suspend fun setLiked(track: Track, liked: Boolean) = withContext(NonCancellable) {
        playerRepository.updateCurrentTrackFavorite(liked)
        try {
            musicRepository.setFavorite(track.uri, MediaType.TRACK, track.itemId, liked)
            if (liked) {
                smartListeningRepository.recordLike(track, track.primaryArtist())
            } else {
                smartListeningRepository.recordUnlike(track, track.primaryArtist())
            }
        } catch (e: Exception) {
            if (playerRepository.queueState.value?.currentItem?.track?.uri == track.uri) {
                playerRepository.updateCurrentTrackFavorite(track.favorite)
            }
            throw e
        }
    }
}

/** The track's first artist as its canonical uri and name, or nothing when the uri is unknown. */
internal fun Track.primaryArtist(): List<Pair<String, String>> {
    val uri = MediaIdentity.canonicalArtistKey(itemId = artistItemId, uri = artistUri) ?: return emptyList()
    val name = trackFirstArtistName(this).ifBlank { "Artist" }
    return listOf(uri to name)
}
