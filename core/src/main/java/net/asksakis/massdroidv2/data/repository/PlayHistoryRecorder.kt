package net.asksakis.massdroidv2.data.repository

import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.data.websocket.ServerMediaItem
import net.asksakis.massdroidv2.data.websocket.ServerQueue
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.PlayOrigin
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.LIBRARY_URI_PREFIX
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.domain.recommendation.distinctGenres
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository

private const val TAG = "PlayerRepo"

/** Below this a track was passed through, not listened to. */
private const val PLAY_HISTORY_MIN_LISTENED_MS = 30_000L

/**
 * Follows what every queue plays, and records a track in the play history when its queue moves off
 * it. Holds the current track of each queue with its genres, until the connection drops.
 */
internal class PlayHistoryRecorder(
    private val scope: CoroutineScope,
    private val imageResolver: ImageUrlResolver,
    private val playHistoryRepository: PlayHistoryRepository,
    private val smartListeningRepository: SmartListeningRepository,
    private val genres: PlayGenreResolver,
    private val libraryArtists: LibraryArtistUris,
    private val generatedQueues: GeneratedQueues,
    private val smartListeningEnabled: () -> Boolean,
    private val clock: () -> Long,
    private val onTrackStarted: (queueId: String, track: Track, artistUris: List<String>) -> Unit,
) {
    /** The track a queue plays, from its start. */
    data class TrackedPlay(
        val track: Track,
        val artists: List<Pair<String, String>>,
        val startTime: Long,
        /**
         * Why the track plays, read when it starts. A play the user asks for sets the queue's
         * mode before the server changes the track, so at the end of the track the mode already
         * belongs to the next one.
         */
        val origin: PlayOrigin
    )

    private val tracking = ConcurrentHashMap<String, TrackedPlay>()
    private val manualSkips = ConcurrentHashMap<String, String>()
    private val replacements = ConcurrentHashMap<String, String>()

    /** What a queue plays now, as the last update of the queue said. */
    fun current(queueId: String): TrackedPlay? = tracking[queueId]

    fun forget(queueId: String) {
        tracking.remove(queueId)
    }

    fun clear() {
        tracking.clear()
        manualSkips.clear()
        replacements.clear()
    }

    /** Records the track that a queue moved off, and follows the one it plays now. */
    fun onQueueUpdated(serverQueue: ServerQueue) {
        val mediaItem = serverQueue.currentItem?.mediaItem ?: return
        val trackUri = mediaItem.uri.takeIf { it.isNotBlank() } ?: return
        val queueId = serverQueue.queueId
        val now = clock()
        generatedQueues.recheck(queueId, trackUri, mediaItem.artists?.firstOrNull()?.name, mediaItem.name)

        val prev = tracking[queueId]
        if (prev != null && prev.track.uri != trackUri) {
            val listenedMs = now - prev.startTime
            val wasManualSkip = manualSkips.remove(queueId) == prev.track.uri
            val wasQueueReplacement = replacements.remove(queueId) == prev.track.uri
            if (prev.track.isSong && shouldRecordPlay(listenedMs, wasManualSkip, wasQueueReplacement)) {
                scope.launch {
                    try {
                        val enrichedTrack = genres.withGenres(prev.track, prev.artists)
                        playHistoryRepository.recordPlay(
                            enrichedTrack, queueId, listenedMs, prev.artists,
                            origin = prev.origin
                        )
                        smartListeningRepository.recordListen(
                            track = enrichedTrack,
                            artists = prev.artists,
                            listenedMs = listenedMs,
                            origin = prev.origin
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Play history failed: ${e.message}")
                    }
                }
            }
        }

        if (prev == null || prev.track.uri != trackUri) {
            Log.d(TAG, "New track: $trackUri")
            // Each artist's uri is resolved once: an async library lookup that lands in between
            // must not give the same artist two uris on one track.
            val artistKeys = mediaItem.artists.orEmpty().map { a ->
                val rawKey = MediaIdentity.canonicalArtistKey(itemId = a.itemId, uri = a.uri)
                if (rawKey == null || rawKey.startsWith(LIBRARY_URI_PREFIX)) rawKey else libraryArtists.resolve(a.name, rawKey)
            }
            val artists = mediaItem.artists.orEmpty().zip(artistKeys)
                .mapNotNull { (artist, key) -> key?.let { it to artist.name } }

            // Start with track-level metadata genres when present, then enrich from artist cache.
            val trackMetadataGenres = normalizeGenres(mediaItem.metadata?.genres)

            // Resolve genres from cache immediately if available. The primary artist's only,
            // see PlayGenreResolver.withGenres.
            val primaryArtist = mediaItem.artists?.firstOrNull()
            val cachedGenres = primaryArtist?.let { genres.cached(it.uri) }.orEmpty()
            val initialGenres = distinctGenres(trackMetadataGenres + cachedGenres)

            val track = mediaItem.toDomainTrack(imageResolver.resolveItemWithAlbumFallback(mediaItem)).copy(
                artistUri = artistKeys.firstOrNull(),
                artistUris = artistKeys.filterNotNull().distinct(),
                genres = initialGenres
            )
            tracking[queueId] = TrackedPlay(track, artists, now, generatedQueues.originOf(queueId))
            onTrackStarted(queueId, track, artists.map { it.first })

            // Fetch genres async when the primary artist's are not cached
            if (primaryArtist != null && primaryArtist.uri.isNotBlank() &&
                genres.cached(primaryArtist.uri) == null
            ) {
                scope.launch { applyGenres(primaryArtist, queueId, trackUri, track.name) }
            }
        }
    }

    /** The genres of the primary artist join those the tracked item already has. */
    private suspend fun applyGenres(artist: ServerMediaItem, queueId: String, trackUri: String, trackName: String) {
        val allGenres = genres.ofArtist(artist, trackName).toMutableSet()
        // Include already-known genres already attached to the tracked item (track metadata / previous cache).
        tracking[queueId]?.track?.genres?.let { allGenres.addAll(it) }
        if (allGenres.isNotEmpty()) {
            tracking.computeIfPresent(queueId) { _, state ->
                if (state.track.uri == trackUri) {
                    state.copy(track = state.track.copy(genres = allGenres.toList()))
                } else state
            }
            Log.d(TAG, "Genres resolved for $trackUri: $allGenres")
        }
    }

    /**
     * Marks that the listener left this track by hand, so it is not filed as a
     * play, without reading anything into why.
     *
     * This is what `previous` does: going back means "I want the one before",
     * not "I dislike this". It used to record a full skip, and since you press
     * it within a second or two of the next track starting, that filed the
     * harshest signal the engine has against a track the listener had not even
     * heard. On a real history 15% of all skips sat in that bucket.
     *
     * [queueId] is the player's ACTIVE queue, here and in [recordManualSkip]: for a sync group
     * member that is the group's queue. With the member's own id the marks missed, and a skip on
     * a group was recorded as a full listen.
     */
    fun markManualTransition(queueId: String) {
        val current = tracking[queueId] ?: return
        if (!smartListeningEnabled()) return
        manualSkips[queueId] = current.track.uri
    }

    /** Like [markManualTransition], and Smart Listening learns that the track was skipped. */
    fun recordManualSkip(queueId: String) {
        val current = tracking[queueId] ?: return
        if (!smartListeningEnabled()) return
        manualSkips[queueId] = current.track.uri
        if (!current.track.isSong) return
        val listenedMs = System.currentTimeMillis() - current.startTime
        scope.launch {
            try {
                smartListeningRepository.recordSkip(current.track, current.artists, listenedMs)
            } catch (e: Exception) {
                Log.w(TAG, "Skip signal failed: ${e.message}")
            }
        }
    }

    /** The app is about to replace the queue, so the track that ends now was not listened to. */
    fun markReplacement(queueId: String) {
        val current = tracking[queueId] ?: return
        replacements[queueId] = current.track.uri
        Log.d(TAG, "Queue replacement flagged for ${current.track.name}")
    }

    fun withdrawReplacement(queueId: String) {
        // Only the mark set for the track still playing; a later track change consumed it already.
        val current = tracking[queueId] ?: return
        if (replacements.remove(queueId, current.track.uri)) {
            Log.d(TAG, "Queue replacement withdrawn for ${current.track.name}")
        }
    }
}

/** The history and the taste it teaches hold songs: no radio station, podcast episode or audiobook. */
private val Track.isSong: Boolean get() = mediaType == MediaType.TRACK

/**
 * Whether a track the queue just moved off counts as listened to.
 *
 * Top-level so it can be tested without standing up a repository: constructing
 * one starts its event collectors, and against mocked flows those throw on a
 * background dispatcher and surface as a failure in whatever test runs next.
 *
 * All three conditions matter, and the middle one is why every transport command
 * that leaves a track by hand must still mark the transition even when it
 * records no opinion: `previous` deliberately files no skip, but if it also
 * stopped marking the move, going back after half a song would be recorded as a
 * genuine play and teach the engine the opposite of what happened.
 */
@VisibleForTesting
internal fun shouldRecordPlay(
    listenedMs: Long,
    wasManualSkip: Boolean,
    wasQueueReplacement: Boolean
): Boolean = listenedMs > PLAY_HISTORY_MIN_LISTENED_MS && !wasManualSkip && !wasQueueReplacement
