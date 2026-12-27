package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.NowPlaying
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player
import org.junit.Test

class RowPlayPauseTest {

    private fun player(state: PlaybackState, title: String? = "Song", available: Boolean = true) = Player(
        playerId = "p",
        displayName = "P",
        available = available,
        state = state,
        currentMedia = title?.let { NowPlaying(title = it) },
    )

    @Test
    fun `a playing player is paused, with or without a title`() {
        assertThat(rowPlayPause(player(PlaybackState.PLAYING))).isEqualTo(RowPlayPause.PAUSE)
        assertThat(rowPlayPause(player(PlaybackState.PLAYING, title = null))).isEqualTo(RowPlayPause.PAUSE)
    }

    @Test
    fun `a paused player is played, with or without a title`() {
        assertThat(rowPlayPause(player(PlaybackState.PAUSED))).isEqualTo(RowPlayPause.PLAY)
        assertThat(rowPlayPause(player(PlaybackState.PAUSED, title = null))).isEqualTo(RowPlayPause.PLAY)
    }

    @Test
    fun `an idle player is played only when something is loaded`() {
        assertThat(rowPlayPause(player(PlaybackState.IDLE))).isEqualTo(RowPlayPause.PLAY)
        assertThat(rowPlayPause(player(PlaybackState.IDLE, title = null))).isEqualTo(RowPlayPause.NONE)
        assertThat(rowPlayPause(player(PlaybackState.IDLE, title = ""))).isEqualTo(RowPlayPause.NONE)
    }

    @Test
    fun `an offline player has no button whatever its last state was`() {
        PlaybackState.entries.forEach { state ->
            assertThat(rowPlayPause(player(state, available = false))).isEqualTo(RowPlayPause.NONE)
        }
    }
}
