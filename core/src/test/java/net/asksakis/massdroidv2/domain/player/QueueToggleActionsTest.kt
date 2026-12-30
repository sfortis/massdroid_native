package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.data.repository.QueueTogglesCache
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import org.junit.Test
import java.io.IOException

class QueueToggleActionsTest {

    private val music = mockk<MusicRepository>(relaxed = true)
    private val toggles = mockk<QueueTogglesCache>(relaxed = true)
    private val actions = QueueToggleActions(music, toggles)

    @Test
    fun `a switch shows its new state before the server is asked`() = runTest {
        assertThat(actions.setAutoplay("q", true).isSuccess).isTrue()

        coVerifyOrder {
            toggles.setOptimistic("q", true)
            music.setAutoplayEnabled("q", true)
        }
        verify(exactly = 0) { toggles.setOptimistic("q", false) }
    }

    @Test
    fun `a switch the server did not take goes back`() = runTest {
        val lost = IOException("gone")
        coEvery { music.setAutoplayEnabled(any(), any()) } throws lost
        coEvery { music.setCrossfadeEnabled(any(), any()) } throws lost

        assertThat(actions.setAutoplay("q", true).exceptionOrNull()).isEqualTo(lost)
        assertThat(actions.setCrossfade("q", false).exceptionOrNull()).isEqualTo(lost)

        verify {
            toggles.setOptimistic("q", false)
            toggles.setCrossfadeOptimistic("q", true)
        }
    }
}
