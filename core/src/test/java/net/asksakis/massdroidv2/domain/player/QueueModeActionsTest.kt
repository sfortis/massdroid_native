package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.QueueSource
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.model.RepeatMode
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.presentation.userMessage
import org.junit.Assert.assertThrows
import org.junit.Test

/** The phone named the reason for a locked shuffle, while the TV sent the command and said nothing. */
class QueueModeActionsTest {

    private val music = mockk<MusicRepository>(relaxed = true)
    private val actions = QueueModeActions(music)

    private fun queue(
        shuffle: Boolean = false,
        repeat: RepeatMode = RepeatMode.OFF,
        dynamic: Boolean = false,
        from: MediaType? = null,
    ) = mockk<QueueState> {
        every { queueId } returns "q"
        every { shuffleEnabled } returns shuffle
        every { repeatMode } returns repeat
        every { isDynamic } returns dynamic
        every { source } returns from?.let { QueueSource("library://x/1", "Name", it) }
    }

    @Test
    fun `shuffle turns to the other state`() = runTest {
        assertThat(actions.toggleShuffle(queue(shuffle = true))).isEqualTo(QueueModeOutcome.Changed)

        coVerify { music.shuffleQueue("q", false) }
    }

    @Test
    fun `repeat goes from off to all to one and back`() = runTest {
        RepeatMode.entries.forEach { actions.cycleRepeat(queue(repeat = it)) }

        coVerify {
            music.repeatQueue("q", RepeatMode.ALL)
            music.repeatQueue("q", RepeatMode.OFF)
            music.repeatQueue("q", RepeatMode.ONE)
        }
    }

    @Test
    fun `a queue fed by a smart playlist refuses both without asking the server`() = runTest {
        val locked = queue(dynamic = true, from = MediaType.PLAYLIST)

        assertThat(actions.toggleShuffle(locked).userMessage()).isEqualTo("Can't shuffle a smart playlist")
        assertThat(actions.cycleRepeat(locked).userMessage()).isEqualTo("Can't repeat a smart playlist")
        assertThat(actions.cycleRepeat(queue(dynamic = true)).userMessage()).isEqualTo("Can't repeat this queue")
        coVerify(exactly = 0) { music.shuffleQueue(any(), any()) }
        coVerify(exactly = 0) { music.repeatQueue(any(), any()) }
    }

    @Test
    fun `a refusal of the server is reported in its own words`() = runTest {
        coEvery { music.shuffleQueue(any(), any()) } throws MaApiException("Queue is locked", 11)

        assertThat(actions.toggleShuffle(queue()).userMessage()).isEqualTo("Couldn't change shuffle. Queue is locked")
    }

    @Test
    fun `leaving the screen is not a failure`() {
        coEvery { music.shuffleQueue(any(), any()) } throws CancellationException("gone")

        assertThrows(CancellationException::class.java) { runTest { actions.toggleShuffle(queue()) } }
    }
}
