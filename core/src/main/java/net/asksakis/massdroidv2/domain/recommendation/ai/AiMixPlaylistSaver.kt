package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Playlist
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** How saving an AI mix as a playlist ended. */
sealed interface AiMixSaveResult {
    /**
     * The playlist [name] holds [saved] of the [total] tracks of the mix. [confirmed] is false
     * when the server did not answer an add call, so some of them may be missing.
     */
    data class Saved(val name: String, val saved: Int, val total: Int, val confirmed: Boolean = true) : AiMixSaveResult

    /**
     * No track was added. [emptyPlaylistLeft] is true when the playlist [name] was created and
     * could not be removed again.
     */
    data class NothingSaved(val name: String, val emptyPlaylistLeft: Boolean) : AiMixSaveResult

    /** The playlist was not created. Nothing was written. */
    data object NotCreated : AiMixSaveResult

    /** The server did not answer the creation of the playlist, which may exist, empty, later. */
    data object NoAnswer : AiMixSaveResult

    /** Another save of a mix is running. Nothing was written. */
    data object Busy : AiMixSaveResult
}

/**
 * Saves the tracks of an AI mix as a Music Assistant playlist, in queue order. It runs only
 * when the listener asks for it.
 *
 * The tracks are added in one call, which keeps the order. When the server refuses that call
 * (one track it cannot add fails the whole list), the tracks are added one by one and a refused
 * track is skipped. A call that got no answer is not repeated, because the list may have been
 * added and a second call would add it twice; the playlist is then reported as saved in full.
 * In the one-by-one pass a call with no answer ends the pass, because a server that stopped
 * answering would otherwise cost the full timeout once per track.
 *
 * A playlist that took no track is removed.
 *
 * The save runs in a scope of its own: the listener asked for a server write, and leaving the
 * screen that asked must not stop it halfway, with an empty or a partial playlist left behind.
 */
@Singleton
class AiMixPlaylistSaver internal constructor(
    private val musicRepository: MusicRepository,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(musicRepository: MusicRepository) : this(musicRepository, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    /** True while a save runs. It outlives the screen that asked, so the guard lives here. */
    private val saving = AtomicBoolean(false)

    /**
     * Saves the mix and returns how it ended. A caller that is cancelled stops waiting; the save
     * goes on. A second save while one runs is refused as [AiMixSaveResult.Busy], because it
     * would create a second playlist.
     */
    suspend fun save(name: String, trackUris: List<String>, today: LocalDate): AiMixSaveResult {
        if (!saving.compareAndSet(false, true)) return AiMixSaveResult.Busy
        return scope.async {
            try {
                saveNow(name, trackUris, today)
            } finally {
                saving.set(false)
            }
        }.await()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun saveNow(name: String, trackUris: List<String>, today: LocalDate): AiMixSaveResult {
        val wanted = name.trim()
        if (wanted.isEmpty() || trackUris.isEmpty()) return AiMixSaveResult.NotCreated
        // The playlist's id belongs to this server. A save that outlives a switch to another
        // server must not send it there.
        val serverId = musicRepository.serverId()
        val playlist = try {
            musicRepository.createPlaylist(freeName(wanted, today))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "mix playlist not created: ${e.logLabel()}")
            return if (e is MaApiException && e.mayHaveTakenEffect) AiMixSaveResult.NoAnswer else AiMixSaveResult.NotCreated
        }
        val progress = Progress(serverId)
        addAll(playlist, trackUris, progress)
        if (progress.saved > 0) return AiMixSaveResult.Saved(playlist.name, progress.saved, trackUris.size, progress.confirmed)
        val removed = progress.sameServer() && remove(playlist)
        return AiMixSaveResult.NothingSaved(playlist.name, emptyPlaylistLeft = !removed)
    }

    /** How many tracks the playlist took or may have taken, and whether the server confirmed each call. */
    private inner class Progress(private val serverId: String?) {
        var saved = 0
        var confirmed = true

        fun sameServer(): Boolean = musicRepository.serverId() == serverId
    }

    /** Adds [uris] and counts in [progress] how many the playlist took. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun addAll(playlist: Playlist, uris: List<String>, progress: Progress) {
        if (!progress.sameServer()) {
            Log.w(TAG, "mix playlist: the app moved to another server before the tracks were added")
            progress.confirmed = false
            return
        }
        try {
            musicRepository.addTracksToPlaylist(playlist, uris)
            progress.saved = uris.size
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is MaApiException && e.mayHaveTakenEffect) {
                progress.saved = uris.size
                progress.confirmed = false
                return
            }
            Log.w(TAG, "mix playlist refused the list (${e.logLabel()}), adding the tracks one by one")
        }
        for (uri in uris) {
            if (!progress.sameServer()) {
                Log.w(TAG, "mix playlist: the app moved to another server, the remaining tracks are not added")
                progress.confirmed = false
                return
            }
            try {
                musicRepository.addTracksToPlaylist(playlist, listOf(uri))
                progress.saved++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is MaApiException && e.mayHaveTakenEffect) {
                    progress.saved++
                    progress.confirmed = false
                    Log.w(TAG, "mix playlist: no answer (${e.logLabel()}), the remaining tracks are not added")
                    return
                }
            }
        }
    }

    /** Removes the playlist that took no track, the way the Library removes one. True when it is gone. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun remove(playlist: Playlist): Boolean =
        try {
            musicRepository.removeFromLibrary(MediaType.PLAYLIST, playlist.uri, playlist.itemId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "empty mix playlist not removed: ${e.javaClass.simpleName}")
            false
        }

    /**
     * [name] when no playlist has it, else the name with the date, and with a counter after the
     * date when that exists too. Names are compared without case. A list that cannot be read
     * leaves the name as it is: the server accepts two playlists with one name.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun freeName(name: String, today: LocalDate): String {
        val taken = try {
            musicRepository.getPlaylists(search = name, limit = NAME_SEARCH_LIMIT).mapTo(HashSet()) { it.name.trim().lowercase() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "playlist names not read: ${e.javaClass.simpleName}")
            return name
        }
        if (name.lowercase() !in taken) return name
        val dated = "$name $today"
        if (dated.lowercase() !in taken) return dated
        return (2..MAX_NAME_COUNTER).map { "$dated ($it)" }.firstOrNull { it.lowercase() !in taken } ?: dated
    }

    private companion object {
        const val TAG = "AiMix"
        const val NAME_SEARCH_LIMIT = 100
        const val MAX_NAME_COUNTER = 20
    }
}
