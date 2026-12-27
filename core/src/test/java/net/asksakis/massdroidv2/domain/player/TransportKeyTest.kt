package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.playback.OfflinePlayPausePolicy.Button
import org.junit.Test

class TransportKeyTest {

    private val playing = Button(shownPlaying = true, pausableOffline = false)
    private val paused = Button(shownPlaying = false, pausableOffline = false)
    private val playingWithoutServer = Button(shownPlaying = true, pausableOffline = true)

    private fun player(available: Boolean = true) =
        Player(playerId = "p", displayName = "Kitchen", available = available, state = PlaybackState.IDLE)

    private fun press(key: TransportKey, chosen: Player?, button: Button, awaited: String? = null) =
        transportKeyAction(key, chosen, awaited, button)

    @Test
    fun `the toggle follows what the button shows`() {
        assertThat(press(TransportKey.PLAY_PAUSE, player(), playing)).isEqualTo(TransportKeyAction.Pause("p"))
        assertThat(press(TransportKey.PLAY_PAUSE, player(), paused)).isEqualTo(TransportKeyAction.Play("p"))
    }

    @Test
    fun `play and pause keys keep their direction whatever the button shows`() {
        listOf(playing, paused).forEach { button ->
            assertThat(press(TransportKey.PLAY, player(), button)).isEqualTo(TransportKeyAction.Play("p"))
            assertThat(press(TransportKey.PAUSE, player(), button)).isEqualTo(TransportKeyAction.Pause("p"))
        }
    }

    @Test
    fun `next and previous go to the chosen player`() {
        assertThat(press(TransportKey.NEXT, player(), playing)).isEqualTo(TransportKeyAction.Next("p"))
        assertThat(press(TransportKey.PREVIOUS, player(), playing)).isEqualTo(TransportKeyAction.Previous("p"))
    }

    @Test
    fun `an offline player is reported for every key`() {
        TransportKey.entries.forEach { key ->
            assertThat(press(key, player(available = false), paused))
                .isEqualTo(TransportKeyAction.ChosenOffline("Kitchen"))
        }
    }

    @Test
    fun `this device's own playback can be paused while the server is away, and nothing else`() {
        val own = player(available = false)
        assertThat(press(TransportKey.PLAY_PAUSE, own, playingWithoutServer)).isEqualTo(TransportKeyAction.Pause("p"))
        assertThat(press(TransportKey.PAUSE, own, playingWithoutServer)).isEqualTo(TransportKeyAction.Pause("p"))
        assertThat(press(TransportKey.NEXT, own, playingWithoutServer))
            .isEqualTo(TransportKeyAction.ChosenOffline("Kitchen"))
    }

    @Test
    fun `while the chosen player is awaited and not listed no speaker is started`() {
        TransportKey.entries.forEach { key ->
            assertThat(press(key, null, paused, awaited = "p")).isEqualTo(TransportKeyAction.ChosenOffline(null))
        }
    }

    @Test
    fun `with no player chosen a press does nothing`() {
        TransportKey.entries.forEach { key ->
            assertThat(press(key, null, paused)).isEqualTo(TransportKeyAction.NoPlayer)
        }
    }
}
