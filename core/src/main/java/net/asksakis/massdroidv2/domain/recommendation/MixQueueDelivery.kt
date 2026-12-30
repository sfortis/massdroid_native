package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.util.tryOrElse

private const val TAG = "MixOrchestrator"

// Chunk size for the retry after the server rejects a whole mix. Small enough
// that one unplayable item costs only a few tracks, large enough that the retry
// is a handful of calls rather than one per track.
private const val PLAY_MEDIA_SALVAGE_CHUNK = 5

/** The part of a delivery result [cooldownFor] needs, so tests need no queue. */
internal interface QueueLoadResultView {
    val acceptedUris: List<String>
    val rejectedUris: List<String>
}

/**
 * What Music Assistant actually took. `playMedia` fails as a whole request, so a
 * mix is not necessarily the mix that got queued: one unloadable track rejects
 * every track travelling with it, and the server has a live bug where a zero year
 * on any item fails the call outright (21 occurrences in 24 hours on a real
 * server). Everything downstream of delivery, cooldowns included, must answer to
 * this rather than to what was built.
 */
internal data class QueueLoadResult(
    override val acceptedUris: List<String>,
    override val rejectedUris: List<String>,
    val replacedQueue: Boolean
) : QueueLoadResultView

/** Puts a built mix on the queue of a player, and logs what the queue holds afterwards. */
class MixQueueDelivery @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
) {
    /**
     * Queue the mix, and if the server chokes on one item, queue the rest anyway.
     *
     * A whole mix is sent as ONE play_media, so a single unplayable item takes
     * all thirty tracks down with it. Music Assistant 2.9.10 fails the entire
     * call with "year must be in 1..9999, not 0" when any track's album carries
     * an invalid release date - the underlying deezer-python guard only catches
     * the literal "0000-00-00", so "0000-01-01" reaches strptime and raises.
     * Nothing is wrong with the mix: it is fully built by then, and the year is
     * album metadata that playback never needs.
     *
     * There is no cheap way to spot the bad item in advance (get_track on it
     * succeeds; only loading its album fails), so this pays nothing in the
     * normal case and only splits after a failure: first into chunks, then, for
     * a chunk that also fails, one track at a time, so only the genuinely
     * unloadable item is lost.
     *
     * The listener's existing queue is assumed intact after a rejected replace.
     * That holds for this failure: the server raises while RESOLVING the items,
     * before it touches the queue, and a successful replace on MA 2.9.1+ is
     * atomic (upstream PR #3753). If a future failure mode ever reported
     * otherwise, this would need to verify the queue rather than assume it.
     */
    internal suspend fun playMediaSalvagingBadItems(queueId: String, uris: List<String>): QueueLoadResult {
        if (uris.isEmpty()) return QueueLoadResult(emptyList(), emptyList(), replacedQueue = false)
        try {
            musicRepository.playMedia(queueId, uris, option = "replace", awaitResponse = true)
            return QueueLoadResult(uris, emptyList(), replacedQueue = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: MaApiException) {
            // Splitting is for a REFUSAL, where the server answered and named the
            // problem, so the bad item can be isolated. A timeout is not an answer: the
            // request may have landed and simply been slow, and splitting it then both
            // risks queueing the same tracks twice and multiplies the wait by the number
            // of chunks. Measured on a briefly slow server, that turned one mix into
            // more than five minutes of apparently frozen UI.
            if (e.isTimeout) throw e
            Log.w(TAG, "play_media refused ${uris.size} tracks (${e.message}), retrying in chunks")
        } catch (e: Exception) {
            Log.w(TAG, "play_media rejected ${uris.size} tracks (${e.message}), retrying in chunks")
        }

        val accepted = mutableListOf<String>()
        val rejected = mutableListOf<String>()
        var first = true
        for (chunk in uris.chunked(PLAY_MEDIA_SALVAGE_CHUNK)) {
            // The first chunk that lands owns the queue; the rest append to it.
            if (sendChunk(queueId, chunk, first)) {
                accepted += chunk
                first = false
                continue
            }
            // One unloadable track fails the whole request it travels in, so a
            // failed chunk is retried a track at a time rather than written off:
            // otherwise a single bad item silently costs up to four good ones.
            for (uri in chunk) {
                if (sendChunk(queueId, listOf(uri), first)) {
                    accepted += uri
                    first = false
                } else {
                    rejected += uri
                }
            }
        }
        Log.d(TAG, "play_media salvage: queued ${accepted.size}, dropped ${rejected.size}")
        if (accepted.isEmpty()) error("Music Assistant rejected every track in this mix")
        return QueueLoadResult(accepted, rejected, replacedQueue = true)
    }

    /** One salvage attempt. False means the server would not take these tracks. */
    private suspend fun sendChunk(queueId: String, uris: List<String>, owns: Boolean): Boolean =
        try {
            musicRepository.playMedia(
                queueId = queueId,
                uris = uris,
                option = if (owns) "replace" else "add",
                awaitResponse = true
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "server would not load ${uris.size} track(s): ${e.message}")
            false
        }

    /**
     * Runs [deliver] with the queue's filter mode set to [mode], and makes the mode stick only
     * if the server takes the list.
     *
     * The mode is set before the call, because the server announces the new current track
     * before it answers and that play must already count as generated. It used to be set with
     * [PlayerRepository.setQueueFilterMode], which also filters the queue at once: that ran on
     * the listener's OWN queue, before the mix replaced it, and stayed applied when the server
     * then refused the mix. Now the queue is filtered only after delivery, and a refusal (an
     * error, or a result [accepted] rejects) puts the previous mode back. A timeout, a lost
     * connection or a cancellation leaves the mode as set, because the list may have landed.
     * [delivered] are the tracks of a list the app chose, which let the mode survive a reconnect.
     */
    suspend fun <T> withGeneratedQueueMode(
        queueId: String,
        mode: PlayerRepository.QueueFilterMode,
        delivered: List<Track> = emptyList(),
        accepted: (T) -> Boolean = { true },
        deliver: suspend () -> T
    ): T {
        val previous = playerRepository.prepareQueueFilterMode(queueId, mode, delivered)
        val outcome = try {
            deliver()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!(e is MaApiException && e.mayHaveTakenEffect)) playerRepository.revertQueueFilterMode(queueId, previous)
            throw e
        }
        if (accepted(outcome)) {
            playerRepository.commitQueueFilterMode(queueId)
        } else {
            playerRepository.revertQueueFilterMode(queueId, previous)
        }
        return outcome
    }

    /**
     * Finds a queued track's origin by its uri, or by the recording when Music
     * Assistant queued another version than the one requested.
     */
    fun originLookup(tracks: List<Track>, origins: Map<String, String>): (Track) -> String? {
        if (origins.isEmpty()) return { null }
        val byRecording = tracks.mapNotNull { t ->
            val origin = origins[t.uri] ?: return@mapNotNull null
            trackIdentityKey(trackFirstArtistName(t), t.name).takeIf { it.isNotBlank() }?.let { it to origin }
        }.toMap()
        return { t ->
            origins[t.uri]
                ?: byRecording[trackIdentityKey(trackFirstArtistName(t), t.name)]
                ?: "origin unknown"
        }
    }

    suspend fun logQueueContents(
        queueId: String,
        source: String,
        awaitQueueItems: Boolean = false,
        origins: (Track) -> String? = { null }
    ) {
        tryOrElse({ e -> Log.w(TAG, "logQueueContents failed: ${e.message}") }) {
            val baselineTrackUri = playerRepository.queueState.value?.currentItem?.track?.uri
                ?: playerRepository.selectedPlayer.value?.currentMedia?.uri
            val items = if (awaitQueueItems) {
                awaitQueueItems(queueId, baselineTrackUri)
            } else {
                musicRepository.getQueueItems(queueId)
            }
            Log.d(TAG, "Queue [$source]: ${items.size} tracks")
            items.forEachIndexed { i, item ->
                val artist = item.track?.artistNames ?: ""
                val name = item.track?.name ?: item.name
                val origin = item.track?.let(origins)?.let { "  [$it]" }.orEmpty()
                Log.d(TAG, "  #${i + 1}: $artist - $name$origin")
            }
        }
    }

    private suspend fun awaitQueueItems(
        queueId: String,
        baselineTrackUri: String?
    ): List<QueueItem> {
        val immediate = musicRepository.getQueueItems(queueId)
        if (immediate.isNotEmpty()) return immediate

        withTimeoutOrNull(4_500L) {
            while (true) {
                val items = musicRepository.getQueueItems(queueId)
                if (items.isNotEmpty()) return@withTimeoutOrNull items

                val currentTrackUri = playerRepository.queueState.value?.currentItem?.track?.uri
                    ?: playerRepository.selectedPlayer.value?.currentMedia?.uri
                if (!currentTrackUri.isNullOrBlank() && currentTrackUri != baselineTrackUri) {
                    val refreshed = musicRepository.getQueueItems(queueId)
                    if (refreshed.isNotEmpty()) return@withTimeoutOrNull refreshed
                }

                withTimeoutOrNull(350L) {
                    playerRepository.queueItemsChanged
                        .filter { it == queueId }
                        .first()
                }
            }
        }

        return musicRepository.getQueueItems(queueId)
    }
}
