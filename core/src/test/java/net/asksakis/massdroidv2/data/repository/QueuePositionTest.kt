package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.data.websocket.ServerQueue
import org.junit.Test

/** A group join seeks to this position, so a stale one sends the music back. */
class QueuePositionTest {

    private val queue = ServerQueue(queueId = "phone", elapsedTime = 12.0)

    @Test
    fun `the time since the capture counts while the player plays`() {
        val position = queue.positionAt(nowMs = 90_000L, capturedAtMs = 10_000L, playing = true)

        assertThat(position.position).isEqualTo(92.0)
    }

    @Test
    fun `a paused queue stays at the captured position`() {
        val position = queue.positionAt(nowMs = 90_000L, capturedAtMs = 10_000L, playing = false)

        assertThat(position.position).isEqualTo(12.0)
    }

    @Test
    fun `a capture without a time or ahead of the clock adds nothing`() {
        assertThat(queue.positionAt(nowMs = 90_000L, capturedAtMs = null, playing = true).position).isEqualTo(12.0)
        assertThat(queue.positionAt(nowMs = 90_000L, capturedAtMs = 95_000L, playing = true).position).isEqualTo(12.0)
    }

    @Test
    fun `a queue without a current track has no length`() {
        assertThat(queue.positionAt(nowMs = 0L, capturedAtMs = null, playing = true).duration).isEqualTo(0.0)
    }
}
