package net.asksakis.massdroidv2.data.ai.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class AiCacheTtlTest {

    private val now = 1_800_000_000_000L
    private val day = TimeUnit.DAYS.toMillis(1)

    private fun row(uri: String?, ageMs: Long) =
        AiTrackResolutionEntity("server", "artist", "title", uri, createdAt = now - ageMs)

    @Test
    fun `a found track counts for 30 days`() {
        assertTrue(AiCacheTtl.isFresh(row("library://track/1", 0), now))
        assertTrue(AiCacheTtl.isFresh(row("library://track/1", 30 * day), now))
        assertFalse(AiCacheTtl.isFresh(row("library://track/1", 30 * day + 1), now))
    }

    @Test
    fun `a not found answer counts for 3 days only`() {
        assertTrue(AiCacheTtl.isFresh(row(null, 3 * day), now))
        assertFalse(AiCacheTtl.isFresh(row(null, 3 * day + 1), now))
        assertTrue(AiCacheTtl.isFresh(row("library://track/1", 4 * day), now))
    }

    @Test
    fun `a row stamped in the future does not count`() {
        assertFalse(AiCacheTtl.isFresh(row("library://track/1", -1), now))
        assertFalse(AiCacheTtl.isFresh(row(null, -day), now))
    }

    @Test
    fun `the sweep cutoffs agree with isFresh`() {
        // deleteExpiredResolutions removes rows with created_at < cutoff, so a row exactly at the cutoff stays.
        for (uri in listOf("library://track/1", null)) {
            val cutoff = if (uri != null) AiCacheTtl.foundCutoff(now) else AiCacheTtl.notFoundCutoff(now)
            val atCutoff = AiTrackResolutionEntity("s", "a", "t", uri, createdAt = cutoff)
            val before = atCutoff.copy(createdAt = cutoff - 1)
            assertTrue(AiCacheTtl.isFresh(atCutoff, now))
            assertFalse(AiCacheTtl.isFresh(before, now))
        }
        assertEquals(now - 30 * day, AiCacheTtl.foundCutoff(now))
        assertEquals(now - 3 * day, AiCacheTtl.notFoundCutoff(now))
    }
}
