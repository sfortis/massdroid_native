package net.asksakis.massdroidv2.domain.player

import android.util.Log
import kotlinx.coroutines.CancellationException
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.PlaylistSortKey
import net.asksakis.massdroidv2.domain.repository.EverythingBlockedException
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import javax.inject.Inject

private const val TAG = "MediaPlayback"
private const val OPTION_ADD = "add"
private const val OPTION_NEXT = "next"

/** What happened when the user asked for something to play or to join the queue. */
sealed interface PlaybackOutcome {
    /** The server took the command. */
    data object Started : PlaybackOutcome

    /**
     * The server did not answer in time. It may still be resolving what was asked, such as a
     * long playlist on a slow provider, and start it afterwards.
     */
    data object MaybeStarted : PlaybackOutcome

    /** Everything in it is by an artist the user blocked, so nothing was sent. */
    data object EverythingBlocked : PlaybackOutcome

    /** The server refused it, or it could not be sent. */
    data class Failed(val cause: Exception) : PlaybackOutcome
}

/**
 * Plays media on a queue for every screen of the phone, so all of them apply the same rules:
 * what the user picks ends the filter of an earlier Smart Mix or radio, what joins the queue
 * leaves it alone, and a play the server has not answered yet is not reported as failed.
 */
class MediaPlaybackActions @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
) {
    /**
     * Sends [uri] to the queue. Without an [option] the server applies its own default for the
     * media type. [sortKey] is the order a container plays in.
     */
    suspend fun play(
        queueId: String,
        uri: String,
        option: String? = null,
        sortKey: PlaylistSortKey? = null,
    ): PlaybackOutcome = send(queueId, filterModeFor(option)) {
        musicRepository.playMedia(queueId, uri, option = option, sortKey = sortKey)
    }

    /** Sends a list of items to the queue in the given order. */
    suspend fun playAll(
        queueId: String,
        uris: List<String>,
        option: String,
        timeoutMs: Long? = null,
    ): PlaybackOutcome = send(queueId, filterModeFor(option)) {
        musicRepository.playMedia(queueId, uris, option = option, timeoutMs = timeoutMs)
    }

    /** Plays a track tapped in the listing of [containerUri] ([MusicRepository.playTappedTrack]). */
    suspend fun playTappedTrack(
        queueId: String,
        trackUri: String,
        containerUri: String?,
        sortKey: PlaylistSortKey? = null,
    ): PlaybackOutcome = send(queueId, QueueFilterMode.NORMAL) {
        musicRepository.playTappedTrack(queueId, trackUri, containerUri, sortKey)
    }

    /** Plays a track and lets a dynamic playlist go on after it ([MusicRepository.playTrackThenFeed]). */
    suspend fun playTrackThenFeed(queueId: String, trackUri: String, feedUri: String): PlaybackOutcome =
        send(queueId, QueueFilterMode.NORMAL) {
            musicRepository.playTrackThenFeed(queueId, trackUri, feedUri)
        }

    suspend fun enqueue(queueId: String, uri: String): PlaybackOutcome = play(queueId, uri, OPTION_ADD)

    suspend fun enqueueNext(queueId: String, uri: String): PlaybackOutcome = play(queueId, uri, OPTION_NEXT)

    /** Starts a server radio of music similar to [uri]. */
    suspend fun startRadio(queueId: String, uri: String): PlaybackOutcome =
        send(queueId, QueueFilterMode.RADIO_SMART) {
            musicRepository.playMedia(queueId, uri, radioMode = true)
        }

    /** The mode a command puts on the queue, or null for one that only adds to what plays. */
    private fun filterModeFor(option: String?): QueueFilterMode? =
        if (option == OPTION_ADD || option == OPTION_NEXT) null else QueueFilterMode.NORMAL

    @Suppress("TooGenericExceptionCaught")
    private suspend fun send(
        queueId: String,
        mode: QueueFilterMode?,
        command: suspend () -> Unit,
    ): PlaybackOutcome = try {
        if (mode != null) playerRepository.setQueueFilterMode(queueId, mode)
        command()
        PlaybackOutcome.Started
    } catch (e: CancellationException) {
        throw e
    } catch (_: EverythingBlockedException) {
        PlaybackOutcome.EverythingBlocked
    } catch (e: Exception) {
        Log.w(TAG, "Playback command failed: ${e.message}")
        if (e is MaApiException && e.isTimeout) PlaybackOutcome.MaybeStarted else PlaybackOutcome.Failed(e)
    }
}
