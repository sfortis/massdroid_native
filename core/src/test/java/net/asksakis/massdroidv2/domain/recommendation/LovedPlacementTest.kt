package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.SeedTrack
import org.junit.Test
import kotlin.random.Random

/**
 * Pins that the listener's loved tracks are placed in a Smart Mix rather than drawn against
 * the discovery candidates (owner, 2026-11-29). Before this, 1 to 3 of 8 injected loved tracks
 * reached a mix, because the draw decided and not the quota.
 */
class LovedPlacementTest {

    private val engine = MixEngine()

    private fun candidate(id: String, artist: String, score: Double, source: CandidateSource) =
        CandidateTrack(
            track = Track(
                itemId = id,
                provider = "deezer",
                name = "Track $id",
                uri = "deezer://track/$id",
                artistNames = artist,
                artistUri = "deezer://artist/$artist",
            ),
            score = score,
            source = source,
        )

    /** Discovery candidates that all outscore a loved track, so a draw would leave the loved ones out. */
    private fun discovery(count: Int) =
        (1..count).map { candidate("d$it", "Artist $it", 0.95, CandidateSource.DISCOVERY) }

    private fun loved(count: Int) =
        (1..count).map { candidate("l$it", "Loved $it", 0.5, CandidateSource.OWN_LOVED) }

    private fun lovedIn(mix: List<Track>) = mix.count { it.uri.startsWith("deezer://track/l") }

    @Test
    fun `every offered loved track is placed inside the target`() {
        for (seed in 1L..20L) {
            val mix = engine.buildFromCandidates(discovery(80) + loved(4), target = 40, randomSeed = seed, discovery = 0.5)

            assertThat(mix).hasSize(40)
            assertThat(lovedIn(mix)).isEqualTo(4)
        }
    }

    @Test
    fun `fewer qualified loved tracks give fewer, and discovery fills the target`() {
        val mix = engine.buildFromCandidates(discovery(80) + loved(2), target = 40, randomSeed = 3L, discovery = 0.5)

        assertThat(mix).hasSize(40)
        assertThat(lovedIn(mix)).isEqualTo(2)
    }

    @Test
    fun `half the loved tracks close the mix and the other half sit in the body`() {
        val tailPicks = mutableSetOf<String>()
        for (seed in 1L..50L) {
            val mix = engine.buildFromCandidates(discovery(80) + loved(4), target = 40, randomSeed = seed, discovery = 0.5)
            val tail = mix.takeLast(MA_AUTOPLAY_SEED_WINDOW)

            assertThat(lovedIn(tail)).isEqualTo(2)
            assertThat(lovedIn(mix.dropLast(MA_AUTOPLAY_SEED_WINDOW))).isEqualTo(2)
            assertThat(mix.first().uri).doesNotContain("track/l")
            tail.filter { it.uri.startsWith("deezer://track/l") }.mapTo(tailPicks) { it.uri }
        }
        // The tail's loved tracks are drawn per mix, so they rotate.
        assertThat(tailPicks).hasSize(4)
    }

    @Test
    fun `an odd count gives the tail the larger half, and one loved track closes the mix`() {
        val three = engine.buildFromCandidates(discovery(80) + loved(3), target = 40, randomSeed = 4L, discovery = 0.5)
        assertThat(lovedIn(three.takeLast(MA_AUTOPLAY_SEED_WINDOW))).isEqualTo(2)
        assertThat(lovedIn(three)).isEqualTo(3)

        val one = engine.buildFromCandidates(discovery(80) + loved(1), target = 40, randomSeed = 4L, discovery = 0.5)
        assertThat(lovedIn(one.takeLast(MA_AUTOPLAY_SEED_WINDOW))).isEqualTo(1)
    }

    @Test
    fun `ten loved tracks put five in the tail and spread five through the body`() {
        for (seed in 1L..50L) {
            val mix = engine.buildFromCandidates(discovery(120) + loved(10), target = 60, randomSeed = seed, discovery = 0.2)
            val body = mix.dropLast(MA_AUTOPLAY_SEED_WINDOW)

            assertThat(lovedIn(mix)).isEqualTo(10)
            assertThat(lovedIn(mix.takeLast(MA_AUTOPLAY_SEED_WINDOW))).isEqualTo(MAX_LOVED_IN_TAIL)
            assertThat(mix.first().uri).doesNotContain("track/l")
            // Spread, not clustered: both halves of the body hold some of them.
            assertThat(lovedIn(body.take(body.size / 2))).isAtLeast(1)
            assertThat(lovedIn(body.drop(body.size / 2))).isAtLeast(1)
        }
    }

    @Test
    fun `a loved track counts against its artist's cap`() {
        val sameArtist = (1..5).map { candidate("x$it", "Loved 1", 0.99, CandidateSource.DISCOVERY) }
        // 31 artists for 40 places give a per-artist cap of 2, and the pool is short enough
        // that everything the caps admit is in the mix.
        val mix = engine.buildFromCandidates(
            discovery(30) + sameArtist + loved(1),
            target = 40,
            randomSeed = 5L,
            discovery = 0.5
        )

        assertThat(mix.map { it.uri }).contains("deezer://track/l1")
        assertThat(mix.count { it.artistNames == "Loved 1" }).isEqualTo(2)
    }

    @Test
    fun `a loved track wins its identity over a discovery copy of the same recording`() {
        // The copy is an off-family discovery: if it won the identity, it would have to be drawn
        // from a large pool and could never close the mix. As the loved track it is always placed,
        // and as the only loved track it always closes the mix.
        val copy = candidate("l1", "Loved 1", 0.99, CandidateSource.DISCOVERY).copy(verified = false)
        for (seed in 1L..30L) {
            val mix = engine.buildFromCandidates(
                discovery(200) + copy + loved(1),
                target = 40,
                randomSeed = seed,
                discovery = 1.0
            )

            assertThat(mix.count { it.uri == "deezer://track/l1" }).isEqualTo(1)
            assertThat(mix.takeLast(MA_AUTOPLAY_SEED_WINDOW).map { it.uri }).contains("deezer://track/l1")
        }
    }

    @Test
    fun `loved artists from fewer recent mixes are tried first, in their own order otherwise`() {
        fun seed(artist: String) = SeedTrack(
            trackUri = "deezer://track/$artist",
            trackName = "Song $artist",
            artistName = artist,
            lastPlayedAt = 0L,
            score = 1.0,
        )
        fun keys(artist: String) = trackArtistCooldownLookupKeys(lovedInjectionTrack(seed(artist)))
        // Rediscovery order A, B, C, D. A was in two recent mixes, C in one, B and D in none.
        val windows = listOf(keys("A") + keys("C"), keys("A"))
        val rows = listOf(seed("A"), seed("B"), seed("C"), seed("D"))

        assertThat(lovedByArtistCooldown(rows, windows).map { it.artistName })
            .containsExactly("B", "D", "C", "A").inOrder()
        assertThat(lovedByArtistCooldown(rows, emptyList())).isEqualTo(rows)
    }

    /** A mixed pool: repeated artists, shared albums, spread scores and some off-family candidates. */
    private fun noLovedPool(): List<CandidateTrack> = (0 until 36).map { i ->
        CandidateTrack(
            track = Track(
                itemId = "n$i",
                provider = "deezer",
                name = "Song $i",
                uri = "deezer://track/n$i",
                artistNames = "Band ${i % 14}",
                artistUri = "deezer://artist/band${i % 14}",
                albumItemId = "al${i % 9}",
                albumUri = "deezer://album/al${i % 9}",
            ),
            score = 0.2 + ((i * 37) % 70) / 100.0,
            verified = i % 5 != 0,
        )
    }

    @Test
    fun `a mix without loved tracks comes out exactly as before loved tracks were placed`() {
        // Expected lists produced by the engine before this change (dev at 1ce9d456) for the
        // same pool, seeds and settings. No loved track means no extra draw from the mix's
        // Random, so the order must not move.
        val expected = mapOf(
            3L to "n22,n5,n20,n30,n15,n27,n4,n33,n7,n9,n3,n26,n28,n11,n16,n32,n1,n17",
            17L to "n16,n21,n15,n19,n8,n23,n27,n29,n31,n32,n12,n28,n11,n24,n7,n13,n9,n17",
        )
        for ((seed, ids) in expected) {
            val mix = engine.buildFromCandidates(noLovedPool(), target = 20, randomSeed = seed, discovery = 0.5)

            assertThat(mix.joinToString(",") { it.itemId }).isEqualTo(ids)
        }
    }

    @Test
    fun `spreadThrough keeps the body order and the opener first`() {
        val body = (0 until 20).map { "b$it" }
        val loved = (0 until 4).map { "l$it" }
        for (seed in 1..50) {
            val merged = spreadThrough(body, loved, Random(seed))

            assertThat(merged.first()).isEqualTo("b0")
            assertThat(merged.filter { it.startsWith("b") }).isEqualTo(body)
            assertThat(merged.filter { it.startsWith("l") }).isEqualTo(loved)
            // Each loved track sits in its own fifth of the body.
            loved.forEachIndexed { i, item ->
                val bodyBefore = merged.subList(0, merged.indexOf(item)).count { it.startsWith("b") }
                assertThat(bodyBefore).isIn(i * 5..(i + 1) * 5)
            }
        }
    }

    @Test
    fun `spreadThrough with no body or no loved tracks returns the other list`() {
        assertThat(spreadThrough(listOf("a", "b"), emptyList(), Random(1))).containsExactly("a", "b").inOrder()
        assertThat(spreadThrough(emptyList(), listOf("l"), Random(1))).containsExactly("l")
    }
}
