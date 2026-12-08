package net.asksakis.massdroidv2.domain.recommendation.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AiMixMaterialDrawTest {

    /** [count] candidates named after [tag], each by its own artist unless [artist] names one for all. */
    private fun pool(tag: String, source: MaterialSource, count: Int, artist: String? = null) = (1..count).map { i ->
        MaterialCandidate("library://track/$tag-$i", "$tag title $i", artist ?: "$tag artist $i", "library://artist/$tag-$i", source)
    }

    private fun pools(liked: Int = 0, organic: Int = 0, unknown: Int = 0, longTerm: Int = 0) = MaterialPools(
        liked = pool("liked", MaterialSource.LIKED, liked),
        playedOrganic = pool("organic", MaterialSource.PLAYED, organic),
        playedUnknown = pool("unknown", MaterialSource.PLAYED, unknown),
        longTerm = pool("old", MaterialSource.LONG_TERM, longTerm),
    )

    private fun List<MaterialTrack>.titled(tag: String) = count { it.title.startsWith("$tag title") }

    private fun List<MaterialTrack>.counts() = listOf(titled("liked"), titled("organic"), titled("unknown"), titled("old"))

    @Test
    fun `full sources give 8 liked, 4 organic, 4 unknown and 4 long term`() {
        val drawn = drawMaterial(pools(30, 30, 30, 30), Random(1))
        assertEquals(20, drawn.size)
        assertEquals(listOf(8, 4, 4, 4), drawn.counts())
    }

    @Test
    fun `slots of a short organic pool go to unknown, and the other way round`() {
        assertEquals(listOf(8, 1, 7, 4), drawMaterial(pools(30, 1, 30, 30), Random(2)).counts())
        assertEquals(listOf(8, 6, 2, 4), drawMaterial(pools(30, 30, 2, 30), Random(2)).counts())
        assertEquals(listOf(8, 0, 8, 4), drawMaterial(pools(30, 0, 30, 30), Random(2)).counts())
    }

    @Test
    fun `slots both played pools leave go to liked first, then long term`() {
        assertEquals(listOf(13, 1, 2, 4), drawMaterial(pools(30, 1, 2, 30), Random(3)).counts())
        assertEquals(listOf(9, 1, 2, 8), drawMaterial(pools(9, 1, 2, 30), Random(3)).counts())
    }

    @Test
    fun `slots a short liked source leaves go to the played pools, organic first`() {
        assertEquals(listOf(3, 9, 4, 4), drawMaterial(pools(3, 30, 30, 30), Random(4)).counts())
        assertEquals(listOf(3, 5, 8, 4), drawMaterial(pools(3, 5, 30, 30), Random(4)).counts())
    }

    @Test
    fun `a thin history gives what there is`() {
        val drawn = drawMaterial(pools(liked = 2, longTerm = 3), Random(5))
        assertEquals(5, drawn.size)
        assertTrue(drawn.size < MATERIAL_MIN_TRACKS)
        assertEquals(emptyList<MaterialTrack>(), drawMaterial(MaterialPools(), Random(5)))
    }

    @Test
    fun `at most two tracks per artist across all sources`() {
        val drawn = drawMaterial(
            MaterialPools(
                liked = pool("liked", MaterialSource.LIKED, 10, artist = "Same Act"),
                playedOrganic = pool("organic", MaterialSource.PLAYED, 10, artist = "SAME  ACT"),
                playedUnknown = pool("unknown", MaterialSource.PLAYED, 10, artist = "Same Act"),
                longTerm = pool("old", MaterialSource.LONG_TERM, 10, artist = "same act"),
            ),
            Random(6),
        )
        assertEquals(2, drawn.size)
    }

    @Test
    fun `a track in two sources is drawn once, as the earlier source`() {
        val liked = listOf(MaterialCandidate("library://track/1", "Song", "Act", "a", MaterialSource.LIKED))
        val played = listOf(MaterialCandidate("deezer://track/9", " song ", "ACT", "b", MaterialSource.PLAYED))
        assertEquals(
            listOf(MaterialTrack("Act", "Song", MaterialSource.LIKED, "library://track/1", "a")),
            drawMaterial(MaterialPools(liked = liked, playedOrganic = played, playedUnknown = played), Random(7)),
        )
    }

    @Test
    fun `a track in both played pools counts as organic`() {
        // Six tracks are in both pools. Counted as unknown they would fill the unknown half too.
        val both = pool("both", MaterialSource.PLAYED, 6)
        val drawn = drawMaterial(
            MaterialPools(playedOrganic = both, playedUnknown = both + pool("unknown", MaterialSource.PLAYED, 30)),
            Random(8),
        )
        assertEquals(6, drawn.titled("both"))
        assertEquals(14, drawn.titled("unknown"))
        val split = drawMaterial(
            MaterialPools(
                liked = pool("liked", MaterialSource.LIKED, 30),
                playedOrganic = both,
                playedUnknown = both,
                longTerm = pool("old", MaterialSource.LONG_TERM, 30),
            ),
            Random(8),
        )
        // The unknown pool is empty once the shared tracks are taken out, so organic takes its free slots.
        assertEquals(6, split.titled("both"))
    }

    @Test
    fun `candidates without an artist or a title are skipped`() {
        val broken = listOf(
            MaterialCandidate("u1", "Title", "  ", "a", MaterialSource.LIKED),
            MaterialCandidate("u2", " ", "Act", "a", MaterialSource.LIKED),
        )
        assertEquals(emptyList<MaterialTrack>(), drawMaterial(MaterialPools(liked = broken), Random(9)))
    }

    @Test
    fun `the draw is random and repeats with the same seed`() {
        val all = pools(40, 40, 40, 40)
        val first = drawMaterial(all, Random(10))
        assertEquals(first, drawMaterial(all, Random(10)))
        assertFalse(first == drawMaterial(all, Random(11)))
    }

    @Test
    fun `the order of the result does not group the sources`() {
        val drawn = drawMaterial(pools(30, 30, 30, 30), Random(12))
        assertFalse(drawn.take(8).all { it.source == MaterialSource.LIKED })
    }

    @Test
    fun `liked and long term tracks are reusable, played ones are not`() {
        assertTrue(MaterialTrack("a", "t", MaterialSource.LIKED).reusable)
        assertTrue(MaterialTrack("a", "t", MaterialSource.LONG_TERM).reusable)
        assertFalse(MaterialTrack("a", "t", MaterialSource.PLAYED).reusable)
    }
}
