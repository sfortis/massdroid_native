package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.PlaylistSortKey
import net.asksakis.massdroidv2.domain.repository.EverythingBlockedException
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import net.asksakis.massdroidv2.presentation.userMessage
import org.junit.Assert.assertThrows
import org.junit.Test

/** Every phone screen plays through these actions, so the rules they share are pinned here once. */
class MediaPlaybackActionsTest {

    private val music = mockk<MusicRepository>(relaxed = true)
    private val players = mockk<PlayerRepository>(relaxed = true)
    private val actions = MediaPlaybackActions(music, players)

    @Test
    fun `a play ends the filter of an earlier mix before it is sent`() = runTest {
        assertThat(actions.play("q", "library://album/1")).isEqualTo(PlaybackOutcome.Started)

        coVerifyOrder {
            players.setQueueFilterMode("q", QueueFilterMode.NORMAL)
            music.playMedia("q", "library://album/1", option = null)
        }
    }

    @Test
    fun `a whole playlist ends the filter too and keeps its order`() = runTest {
        actions.play("q", "library://playlist/1", "replace", PlaylistSortKey.POSITION)

        verify { players.setQueueFilterMode("q", QueueFilterMode.NORMAL) }
        coVerify {
            music.playMedia("q", "library://playlist/1", option = "replace", sortKey = PlaylistSortKey.POSITION)
        }
    }

    @Test
    fun `what joins the queue leaves the filter of the playing mix alone`() = runTest {
        actions.enqueue("q", "library://track/1")
        actions.enqueueNext("q", "library://track/2")
        actions.playAll("q", listOf("library://track/3"), "add")

        verify(exactly = 0) { players.setQueueFilterMode(any(), any()) }
        coVerify { music.playMedia("q", "library://track/1", option = "add") }
        coVerify { music.playMedia("q", "library://track/2", option = "next") }
    }

    @Test
    fun `a radio filters the queue as a radio`() = runTest {
        actions.startRadio("q", "library://track/1")

        verify { players.setQueueFilterMode("q", QueueFilterMode.RADIO_SMART) }
        coVerify { music.playMedia("q", "library://track/1", radioMode = true) }
    }

    @Test
    fun `an unanswered play is not reported as failed`() = runTest {
        failWith(MaApiException("timeout", TIMEOUT_CODE))

        val outcome = actions.play("q", "library://playlist/1")

        assertThat(outcome).isEqualTo(PlaybackOutcome.MaybeStarted)
        assertThat(outcome.userMessage("Couldn't start playback")).isNull()
    }

    @Test
    fun `a refusal says what failed and why`() = runTest {
        failWith(MaApiException("Player is locked", REFUSED_CODE))

        assertThat(actions.play("q", "library://track/1").userMessage("Couldn't start playback"))
            .isEqualTo("Couldn't start playback. Player is locked")
    }

    @Test
    fun `a lost connection is named as one`() = runTest {
        failWith(MaApiException("socket closed", CONNECTION_LOST_CODE))

        assertThat(actions.play("q", "library://track/1").userMessage("Couldn't start playback"))
            .isEqualTo("Couldn't start playback. Not connected to the server")
    }

    @Test
    fun `blocked music is named and not called a failure`() = runTest {
        failWith(EverythingBlockedException("library://album/1"))

        val outcome = actions.play("q", "library://album/1")

        assertThat(outcome).isEqualTo(PlaybackOutcome.EverythingBlocked)
        assertThat(outcome.userMessage("Couldn't start playback"))
            .isEqualTo("Everything here is by an artist you blocked")
    }

    @Test
    fun `leaving the screen cancels the play and reports nothing`() {
        failWith(CancellationException("left"))

        assertThrows(CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { actions.play("q", "library://track/1") }
        }
    }

    private fun failWith(error: Throwable) {
        coEvery { music.playMedia(any(), any<String>(), any(), any(), any(), any()) } throws error
    }

    private companion object {
        const val TIMEOUT_CODE = -2
        const val CONNECTION_LOST_CODE = -3
        const val REFUSED_CODE = 11
    }
}
