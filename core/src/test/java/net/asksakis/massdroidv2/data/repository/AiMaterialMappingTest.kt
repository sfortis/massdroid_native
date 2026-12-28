package net.asksakis.massdroidv2.data.repository

import net.asksakis.massdroidv2.data.database.AI_MATERIAL_CREDIT_SEPARATOR
import net.asksakis.massdroidv2.data.database.AiMaterialRow
import net.asksakis.massdroidv2.domain.recommendation.ai.MaterialSource
import net.asksakis.massdroidv2.domain.recommendation.isFullListen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMaterialMappingTest {

    private val now = 1_800_000_000_000L
    private val fourMinutes = 240.0

    @Test
    fun `an organic play counts from 30 seconds`() {
        assertEquals(AiPlayedPool.ORGANIC, aiPlayedPoolOf("organic", 30_000, fourMinutes))
        assertEquals(AiPlayedPool.ORGANIC, aiPlayedPoolOf("organic", 45_000, null))
        assertNull(aiPlayedPoolOf("organic", 29_999, fourMinutes))
        assertNull(aiPlayedPoolOf("organic", null, fourMinutes))
    }

    @Test
    fun `an unknown play counts only as a full listen`() {
        assertEquals(AiPlayedPool.UNKNOWN, aiPlayedPoolOf("unknown", 180_000, fourMinutes))
        assertEquals(AiPlayedPool.UNKNOWN, aiPlayedPoolOf("unknown", 240_000, fourMinutes))
        assertNull("just under 75 percent", aiPlayedPoolOf("unknown", 179_999, fourMinutes))
        assertNull("a partial listen", aiPlayedPoolOf("unknown", 60_000, fourMinutes))
    }

    @Test
    fun `an unknown play of a track with no duration never counts`() {
        assertNull(aiPlayedPoolOf("unknown", 600_000, null))
        assertNull(aiPlayedPoolOf("unknown", 600_000, 0.0))
    }

    @Test
    fun `a full listen of a very short track still needs 30 seconds`() {
        assertNull(aiPlayedPoolOf("unknown", 20_000, 20.0))
    }

    @Test
    fun `plays served by a mix never count`() {
        for (origin in listOf("smart_mix", "genre_radio", "ai_mix")) {
            assertNull(origin, aiPlayedPoolOf(origin, 240_000, fourMinutes))
        }
    }

    @Test
    fun `an origin this build does not know is left out, not read as unknown`() {
        assertNull(aiPlayedPoolOf("some_future_origin", 240_000, fourMinutes))
        assertNull(aiPlayedPoolOf(null, 240_000, fourMinutes))
        assertNull(aiPlayedPoolOf("", 240_000, fourMinutes))
    }

    @Test
    fun `the full listen rule is the 75 percent tier`() {
        assertTrue(isFullListen(75_000, 100.0))
        assertFalse(isFullListen(74_999, 100.0))
        assertFalse(isFullListen(null, 100.0))
        assertFalse(isFullListen(75_000, null))
    }

    private val day = 86_400_000L

    private fun row(uri: String, origin: String? = null, listenedMs: Long? = null, score: Double = 0.5, updatedAt: Long = now) =
        AiMaterialRow(uri, "title $uri", "artist $uri", "library://artist/$uri", score, updatedAt, origin, listenedMs, fourMinutes)

    @Test
    fun `rows are sorted into the four pools`() {
        val pools = aiMaterialPools(
            liked = listOf(row("liked")),
            played = listOf(
                row("organic", "organic", 40_000),
                row("unknown-full", "unknown", 230_000),
                row("unknown-partial", "unknown", 90_000),
                row("mix", "smart_mix", 240_000),
            ),
            longTerm = listOf(row("old")),
            nowMs = now,
        )
        assertEquals(listOf("liked"), pools.liked.map { it.trackUri })
        assertEquals(listOf("organic"), pools.playedOrganic.map { it.trackUri })
        assertEquals(listOf("unknown-full"), pools.playedUnknown.map { it.trackUri })
        assertEquals(listOf("old"), pools.longTerm.map { it.trackUri })
        assertEquals(MaterialSource.LIKED, pools.liked.single().source)
        assertEquals(MaterialSource.PLAYED, pools.playedOrganic.single().source)
        assertEquals(MaterialSource.PLAYED, pools.playedUnknown.single().source)
        assertEquals(MaterialSource.LONG_TERM, pools.longTerm.single().source)
        assertEquals("artist organic", pools.playedOrganic.single().artist)
    }

    @Test
    fun `a track played under both origins is in both pools, for the draw to count as organic`() {
        val pools = aiMaterialPools(
            liked = emptyList(),
            played = listOf(row("both", "organic", 40_000), row("both", "unknown", 240_000)),
            longTerm = emptyList(),
            nowMs = now,
        )
        assertEquals(listOf("both"), pools.playedOrganic.map { it.trackUri })
        assertEquals(listOf("both"), pools.playedUnknown.map { it.trackUri })
    }

    @Test
    fun `a played track whose score has faded away is left out`() {
        // The query passes every stored score above zero. 0.08 is above the forgotten threshold
        // today and below it after one half-life.
        val pools = aiMaterialPools(
            liked = emptyList(),
            played = listOf(
                row("fresh", "organic", 40_000, score = 0.08, updatedAt = now),
                row("faded", "organic", 40_000, score = 0.08, updatedAt = now - 60 * day),
                row("zero", "organic", 40_000, score = 0.0),
            ),
            longTerm = emptyList(),
            nowMs = now,
        )
        assertEquals(listOf("fresh"), pools.playedOrganic.map { it.trackUri })
    }

    @Test
    fun `long-term favourites are ranked by the score as it stands today`() {
        // "old-high" has the highest stored score and the lowest today: 0.9 after four half-lives is 0.056.
        val pools = aiMaterialPools(
            liked = emptyList(),
            played = emptyList(),
            longTerm = listOf(
                row("old-high", score = 0.9, updatedAt = now - 240 * day),
                row("recent-mid", score = 0.6, updatedAt = now - 91 * day),
                row("recent-low", score = 0.4, updatedAt = now - 91 * day),
                row("forgotten", score = 0.5, updatedAt = now - 400 * day),
            ),
            nowMs = now,
        )
        assertEquals(listOf("recent-mid", "recent-low", "old-high"), pools.longTerm.map { it.trackUri })
    }

    @Test
    fun `the long-term pool holds at most its size, the highest first`() {
        val rows = (1..AI_MATERIAL_LONG_TERM_POOL + 50).map { row("t$it", score = 0.3 + it / 1000.0, updatedAt = now - 100 * day) }
        val pools = aiMaterialPools(emptyList(), emptyList(), rows.shuffled(), now)
        assertEquals(AI_MATERIAL_LONG_TERM_POOL, pools.longTerm.size)
        assertEquals("t${AI_MATERIAL_LONG_TERM_POOL + 50}", pools.longTerm.first().trackUri)
    }

    @Test
    fun `credited artists are split on the separator, commas and ampersands stay in the names`() {
        val sep = AI_MATERIAL_CREDIT_SEPARATOR
        val credited = row("duet").copy(
            creditedNames = "Tyler, the Creator${sep}Simon & Garfunkel",
            creditedUris = "library://artist/1${sep}deezer://artist/2",
        )
        val candidate = aiMaterialPools(listOf(credited), emptyList(), emptyList(), now).liked.single()
        assertEquals(listOf("Tyler, the Creator", "Simon & Garfunkel"), candidate.creditedNames)
        assertEquals(listOf("library://artist/1", "deezer://artist/2"), candidate.creditedUris)
        assertEquals(emptyList<String>(), aiMaterialPools(listOf(row("solo")), emptyList(), emptyList(), now).liked.single().creditedNames)
    }
}
