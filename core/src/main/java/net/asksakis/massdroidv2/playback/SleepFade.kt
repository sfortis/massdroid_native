package net.asksakis.massdroidv2.playback

import android.util.Log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.PlayerType
import net.asksakis.massdroidv2.domain.player.leadsVolumeGroup
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.util.tryOrElse

/**
 * The end of a sleep timer: it lowers the volume of one player in steps, stops it, and puts the
 * volume back. A cancelled fade puts it back too.
 *
 * A player that leads a group fades with its members, because stopping it stops them. Each member
 * goes down from its own level: Music Assistant loses the balance of a group that reaches zero,
 * so its group volume command could not restore it. Every other player fades alone.
 *
 * @param setVolume sends one player's level.
 * @param stop pauses the player at the end of the fade.
 */
class SleepFade(
    private val playerRepository: PlayerRepository,
    private val setVolume: suspend (playerId: String, level: Int) -> Unit,
    private val stop: suspend (playerId: String) -> Unit,
) {
    suspend fun run(playerId: String) {
        val original = levelsOf(playerId)
        val shown = original.toMutableMap()
        try {
            for (step in STEPS - 1 downTo 0) {
                coroutineScope {
                    launch { send(original.mapValues { (_, level) -> level * step / STEPS }, shown, STEP_MS) }
                    delay(STEP_MS)
                }
            }
            stop(playerId)
            // The sound has to be gone before the volume comes back.
            delay(STOP_SETTLE_MS)
        } finally {
            withContext(NonCancellable) { send(original, shown, RESTORE_TIMEOUT_MS) }
        }
    }

    private fun levelsOf(playerId: String): Map<String, Int> {
        val players = playerRepository.players.value
        val player = players.firstOrNull { it.playerId == playerId } ?: return emptyMap()
        val faded = if (leadsVolumeGroup(player)) players.filter { fadesWith(player, it) } else listOf(player)
        return faded.associate { it.playerId to it.volumeLevel }
    }

    /** A group player has no output of its own, so only its members fade. */
    private fun fadesWith(leader: Player, player: Player): Boolean =
        if (player.playerId == leader.playerId) leader.type != PlayerType.GROUP else player.playerId in leader.groupChilds

    /**
     * Sends the [levels] that differ from [shown]. A server that does not answer in [timeoutMs]
     * is not waited for, so a slow connection cannot keep the music playing past its time.
     */
    private suspend fun send(levels: Map<String, Int>, shown: MutableMap<String, Int>, timeoutMs: Long) {
        val changed = levels.filter { (id, level) -> shown[id] != level }
        shown.putAll(changed)
        withTimeoutOrNull(timeoutMs) {
            changed.forEach { (id, level) ->
                launch { tryOrElse({ Log.w(TAG, "Fade volume not sent: ${it.message}") }) { setVolume(id, level) } }
            }
        }
    }

    companion object {
        private const val TAG = "SleepFade"
        private const val STEP_MS = 500L
        private const val STEPS = 60
        private const val STOP_SETTLE_MS = 2_000L
        private const val RESTORE_TIMEOUT_MS = 10_000L

        /** How long before the end of the timer the fade starts. */
        const val DURATION_MS = STEPS * STEP_MS
    }
}
