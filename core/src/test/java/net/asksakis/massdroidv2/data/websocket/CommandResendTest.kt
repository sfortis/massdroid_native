package net.asksakis.massdroidv2.data.websocket

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** When a command of the user is sent again, decided by the error code and never by its text. */
class CommandResendTest {

    private val client = mockk<MaWebSocketClient>(relaxed = true) {
        every { connectionState } returns MutableStateFlow(ConnectionState.Disconnected)
    }
    private var sent = 0

    /** The client fails with [codes], one for each attempt, and then succeeds. */
    private fun failingWith(vararg codes: Int) {
        coEvery { client.sendCommand(any(), any(), any(), any(), any()) } answers {
            val code = codes.getOrNull(sent++)
            if (code != null) throw MaApiException("connection closed, timed out", code)
            null
        }
    }

    private suspend fun like(): Boolean = client.sendCommandWithRetry(
        MaCommands.Music.FAVORITES_ADD, FavoriteAddArgs(item = "library://track/1"),
        maxAttempts = 3, retryOn = MaApiException::isTransient
    )

    @Test
    fun `a busy server, a timeout and a lost socket are asked again`() = runTest {
        for (code in listOf(17, MaApiException.TIMEOUT_CODE, MaApiException.CONNECTION_LOST_CODE)) {
            sent = 0
            failingWith(code)
            assertThat(like()).isTrue()
            assertThat(sent).isEqualTo(2)
        }
        verify(exactly = 1) { client.reconnectNow(any()) }
    }

    @Test
    fun `a refusal is final whatever its text says`() = runTest {
        failingWith(2)

        val error = runCatching { like() }.exceptionOrNull() as MaApiException

        assertThat(error.code).isEqualTo(2)
        assertThat(sent).isEqualTo(1)
    }

    @Test
    fun `the last failure is thrown`() = runTest {
        failingWith(17, 17, 17, 17)

        assertThat(runCatching { like() }.isFailure).isTrue()
        assertThat(sent).isEqualTo(3)
    }

    @Test
    fun `a command that is no longer wanted is dropped`() = runTest {
        failingWith(MaApiException.CONNECTION_LOST_CODE)

        val wentOut = client.sendCommandWithRetry(
            MaCommands.Music.FAVORITES_ADD, FavoriteAddArgs(item = "library://track/1"),
            stillWanted = { false }, retryOn = MaApiException::isConnectionLost
        )

        assertThat(wentOut).isFalse()
        assertThat(sent).isEqualTo(1)
    }
}
