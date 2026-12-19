package net.asksakis.massdroidv2.data.musicbrainz

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The hold after a 503 doubles while the 503s keep coming. A fixed ten seconds
 * retried once was usually still inside the server's busy spell: 86 give-ups in
 * one field day, at one to three requests a minute from our side.
 */
class MusicBrainzRateLimiterTest {

    @Test
    fun `the hold doubles on consecutive rate limits and stops at the cap`() {
        assertThat(MusicBrainzRateLimiter.penaltyMs(1, null)).isEqualTo(10_000L)
        assertThat(MusicBrainzRateLimiter.penaltyMs(2, null)).isEqualTo(20_000L)
        assertThat(MusicBrainzRateLimiter.penaltyMs(3, null)).isEqualTo(40_000L)
        assertThat(MusicBrainzRateLimiter.penaltyMs(4, null)).isEqualTo(60_000L)
        assertThat(MusicBrainzRateLimiter.penaltyMs(40, null)).isEqualTo(60_000L)
    }

    @Test
    fun `a longer Retry-After from the server wins, a shorter one does not shrink the hold`() {
        assertThat(MusicBrainzRateLimiter.penaltyMs(1, retryAfterSeconds = 30)).isEqualTo(30_000L)
        assertThat(MusicBrainzRateLimiter.penaltyMs(3, retryAfterSeconds = 5)).isEqualTo(40_000L)
        assertThat(MusicBrainzRateLimiter.penaltyMs(1, retryAfterSeconds = 600)).isEqualTo(60_000L)
    }

    @Test
    fun `a priority caller takes the next slot before background callers that waited longer`() = runTest {
        val limiter = MusicBrainzRateLimiter { testScheduler.currentTime }
        val granted = mutableListOf<Pair<String, Long>>()
        for (name in listOf("b1", "b2", "b3")) {
            launch { limiter.acquire(); granted += name to testScheduler.currentTime }
        }
        testScheduler.advanceTimeBy(100)
        launch { limiter.acquire(priority = true); granted += "screen" to testScheduler.currentTime }
        testScheduler.advanceUntilIdle()

        assertThat(granted).containsExactly("b1" to 0L, "screen" to 1_500L, "b2" to 3_000L, "b3" to 4_500L).inOrder()
    }

    @Test
    fun `a cancelled priority caller does not hold the background back`() = runTest {
        val limiter = MusicBrainzRateLimiter { testScheduler.currentTime }
        limiter.acquire()
        val screen = launch { limiter.acquire(priority = true) }
        testScheduler.advanceTimeBy(100)
        screen.cancel()
        var background = -1L
        launch { limiter.acquire(); background = testScheduler.currentTime }
        testScheduler.advanceUntilIdle()

        assertThat(background).isEqualTo(1_500L)
    }

    @Test
    fun `the back-off holds a priority caller too`() = runTest {
        val limiter = MusicBrainzRateLimiter { testScheduler.currentTime }
        limiter.acquire()
        limiter.backOff(null)
        var screen = -1L
        launch { limiter.acquire(priority = true); screen = testScheduler.currentTime }
        testScheduler.advanceUntilIdle()

        assertThat(screen).isEqualTo(11_500L)
    }
}
