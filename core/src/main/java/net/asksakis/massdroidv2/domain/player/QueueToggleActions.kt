package net.asksakis.massdroidv2.domain.player

import android.util.Log
import kotlinx.coroutines.CancellationException
import net.asksakis.massdroidv2.data.repository.QueueTogglesCache
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import javax.inject.Inject

private const val TAG = "QueueToggleActions"

/**
 * Autoplay and crossfade on and off, for the Now Playing button and the player settings.
 *
 * A change shows at once, before the server answers, and goes back when the server refuses it or
 * the command is lost: a switch left on would claim that Autoplay is on, and the queue just ends.
 */
class QueueToggleActions @Inject constructor(
    private val musicRepository: MusicRepository,
    private val toggles: QueueTogglesCache,
) {
    suspend fun setAutoplay(queueId: String, enabled: Boolean): Result<Unit> = change(
        name = "autoplay",
        show = { toggles.setOptimistic(queueId, it) },
        enabled = enabled,
        send = { musicRepository.setAutoplayEnabled(queueId, enabled) },
    )

    suspend fun setCrossfade(queueId: String, enabled: Boolean): Result<Unit> = change(
        name = "crossfade",
        show = { toggles.setCrossfadeOptimistic(queueId, it) },
        enabled = enabled,
        send = { musicRepository.setCrossfadeEnabled(queueId, enabled) },
    )

    private suspend fun change(
        name: String,
        show: (Boolean) -> Unit,
        enabled: Boolean,
        send: suspend () -> Unit,
    ): Result<Unit> {
        show(enabled)
        return try {
            send()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$name toggle failed: ${e.message}")
            show(!enabled)
            Result.failure(e)
        }
    }
}
