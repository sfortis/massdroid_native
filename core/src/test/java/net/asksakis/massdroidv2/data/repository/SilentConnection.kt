package net.asksakis.massdroidv2.data.repository

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.StateFlow
import net.asksakis.massdroidv2.data.websocket.ConnectionState

/**
 * A connection state whose collector never gets a value. The repository forgets the queue modes and
 * the position for the initial Disconnected state on IO, and that could land after a test has set them.
 */
internal fun silentConnection(): StateFlow<ConnectionState> = mockk {
    every { value } returns ConnectionState.Disconnected
    coEvery { collect(any()) } coAnswers { awaitCancellation() }
}
