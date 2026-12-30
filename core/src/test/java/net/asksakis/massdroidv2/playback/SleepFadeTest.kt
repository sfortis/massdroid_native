package net.asksakis.massdroidv2.playback

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.PlayerType
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SleepFadeTest {

    private val players = MutableStateFlow(listOf(player("kitchen", 60), player("hall", 40)))
    private val repository = mockk<PlayerRepository> { every { players } returns this@SleepFadeTest.players }
    private val sent = mutableListOf<Pair<String, Int>>()
    private val events = mutableListOf<String>()

    private val fade = SleepFade(
        playerRepository = repository,
        setVolume = { id, level -> sent += id to level; events += "volume" },
        stop = { events += "stop $it" },
    )

    private fun player(id: String, volume: Int, type: PlayerType = PlayerType.PLAYER, members: List<String> = emptyList()) =
        Player(playerId = id, displayName = id, type = type, volumeLevel = volume, groupChilds = members)

    private fun levels(id: String) = sent.filter { it.first == id }.map { it.second }

    @Test
    fun `the volume goes down to zero, the player stops, and the volume comes back`() = runTest {
        fade.run("kitchen")

        val levels = levels("kitchen")
        assertThat(levels.dropLast(1)).isInStrictOrder(reverseOrder<Int>())
        assertThat(levels.dropLast(1).last()).isEqualTo(0)
        assertThat(levels.last()).isEqualTo(60)
        assertThat(events.takeLast(3)).containsExactly("volume", "stop kitchen", "volume").inOrder()
        assertThat(levels("hall")).isEmpty()
    }

    @Test
    fun `a cancelled fade puts the volume back and does not stop the player`() = runTest {
        val job = launch { fade.run("kitchen") }
        advanceTimeBy(SleepFade.DURATION_MS / 2)
        assertThat(levels("kitchen").last()).isLessThan(60)

        job.cancel()
        advanceUntilIdle()

        assertThat(levels("kitchen").last()).isEqualTo(60)
        assertThat(events).doesNotContain("stop kitchen")
    }

    @Test
    fun `a fade of another player does not touch the first one's volume again`() = runTest {
        val first = launch { fade.run("kitchen") }
        advanceTimeBy(SleepFade.DURATION_MS / 2)
        first.cancel()
        advanceUntilIdle()
        val afterCancel = levels("kitchen").size

        fade.run("hall")

        assertThat(levels("kitchen")).hasSize(afterCancel)
        assertThat(levels("hall").last()).isEqualTo(40)
    }

    @Test
    fun `a group fades every member from its own level and restores the balance`() = runTest {
        players.value += player("group", 0, PlayerType.GROUP, members = listOf("kitchen", "hall"))

        fade.run("group")

        assertThat(levels("group")).isEmpty()
        assertThat(levels("kitchen").takeLast(2)).containsExactly(0, 60).inOrder()
        assertThat(levels("hall").takeLast(2)).containsExactly(0, 40).inOrder()
        assertThat(events).contains("stop group")
    }

    @Test
    fun `a player that leads a group fades with it, a member alone does not`() = runTest {
        players.value = listOf(player("kitchen", 60, members = listOf("kitchen", "hall")), player("hall", 40))

        fade.run("hall")
        assertThat(levels("kitchen")).isEmpty()

        fade.run("kitchen")
        assertThat(levels("kitchen").last()).isEqualTo(60)
        assertThat(levels("hall").last()).isEqualTo(40)
    }

    @Test
    fun `a server that does not answer cannot delay the stop`() = runTest {
        var stoppedAt = 0L
        val stuck = SleepFade(repository, setVolume = { _, _ -> awaitCancellation() }, stop = { stoppedAt = currentTime })

        stuck.run("kitchen")

        assertThat(stoppedAt).isEqualTo(SleepFade.DURATION_MS)
    }
}
