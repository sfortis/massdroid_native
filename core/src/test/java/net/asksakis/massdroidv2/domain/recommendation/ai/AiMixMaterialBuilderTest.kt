package net.asksakis.massdroidv2.domain.recommendation.ai

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiMixLogEntity
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import net.asksakis.massdroidv2.domain.repository.BlockedArtistInfo
import net.asksakis.massdroidv2.domain.repository.MixExcludedTracks
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AiMixMaterialBuilderTest {

    private val now = 1_800_000_000_000L
    private val history = mockk<PlayHistoryRepository>()
    private val listening = mockk<SmartListeningRepository>()
    private val dao = mockk<AiCacheDao>()
    private val builder = AiMixMaterialBuilder(history, listening, dao)

    private fun candidate(name: String, source: MaterialSource = MaterialSource.LIKED) =
        MaterialCandidate("library://track/$name", "Song $name", "Act $name", "library://artist/$name", source)

    private fun given(
        pools: MaterialPools,
        blocked: List<BlockedArtistInfo> = emptyList(),
        excluded: Set<String> = emptySet(),
        excludedKeys: Set<String> = emptySet(),
        notForMe: List<String> = emptyList(),
        mixes: List<AiMixLogEntity> = emptyList(),
    ) {
        coEvery { history.getAiMaterialPools(now) } returns pools
        coEvery { history.getRecentlyDislikedArtistNames(any()) } returns notForMe
        coEvery { listening.getBlockedArtists() } returns blocked
        coEvery { listening.getBlockedArtistUris() } returns blocked.mapTo(HashSet()) { it.artistUri }
        coEvery { listening.getMixExcludedTracks() } returns MixExcludedTracks(excluded, excludedKeys)
        coEvery { dao.recentMixes(any(), any()) } returns mixes
    }

    private fun build(serverId: String? = "server-1") = runBlocking { builder.build(serverId, now, Random(1)) }

    @Test
    fun `tracks of blocked artists and excluded tracks are not drawn`() {
        given(
            pools = MaterialPools(
                liked = listOf(candidate("kept"), candidate("blocked-by-uri"), candidate("excluded")),
                playedOrganic = listOf(
                    MaterialCandidate("deezer://track/9", "Other Song", "ÁCT blocked-by-name", "deezer://artist/9", MaterialSource.PLAYED),
                ),
            ),
            blocked = listOf(
                BlockedArtistInfo("library://artist/blocked-by-uri", null, 2),
                BlockedArtistInfo("library://artist/elsewhere", "Act blocked-by-name", 1),
            ),
            excluded = setOf("library://track/excluded"),
        )
        val kept = MaterialTrack("Act kept", "Song kept", MaterialSource.LIKED, "library://track/kept", "library://artist/kept")
        assertEquals(listOf(kept), build().tracks)
    }

    @Test
    fun `dislikes list blocked artists first, newest first, then not for me, each once`() {
        given(
            pools = MaterialPools(),
            blocked = listOf(
                BlockedArtistInfo("a1", "Older Block", 10),
                BlockedArtistInfo("a2", "Newer Block", 20),
                BlockedArtistInfo("a3", null, 30),
            ),
            notForMe = listOf("Skipped Act", "newer block", " "),
        )
        assertEquals(listOf("Newer Block", "Older Block", "Skipped Act"), build().dislikedArtists)
    }

    @Test
    fun `server favorites join the liked pool and pass the same exclusions`() {
        given(pools = MaterialPools(), excluded = setOf("library://track/excluded"))
        val material = runBlocking {
            builder.build("server-1", now, Random(1), extraLiked = listOf(candidate("favorite"), candidate("excluded")))
        }
        assertEquals(listOf("Song favorite"), material.tracks.map { it.title })
    }

    @Test
    fun `at most ten disliked names`() {
        assertEquals(10, dislikedNames((1..8).map { "Block $it" }, (1..8).map { "Skip $it" }).size)
    }

    @Test
    fun `recent mixes come from the log of this server`() {
        given(
            pools = MaterialPools(),
            mixes = listOf(AiMixLogEntity(1, "server-1", now, "model", "late night synths", listOf("One", "Two"), listOf("u1"), 900)),
        )
        assertEquals(listOf(RecentAiMix("late night synths", listOf("One", "Two"))), build().recentMixes)
        coVerify(exactly = 1) { dao.recentMixes("server-1", MATERIAL_RECENT_MIXES * 2) }
    }

    @Test
    fun `described mixes count only among the newest, and do not push plain mixes out`() {
        val described = (1..MATERIAL_RECENT_MIXES).map {
            AiMixLogEntity(it.toLong(), "server-1", now - it, "model", "described $it", listOf("D$it"), listOf("d$it"), 900, described = true)
        }
        val plain = (1..MATERIAL_RECENT_MIXES + 1).map {
            AiMixLogEntity(100L + it, "server-1", now - 100 - it, "model", "plain $it", listOf("P$it"), listOf("p$it"), 900)
        }
        val olderDescribed = AiMixLogEntity(50L, "server-1", now - 103 - 1, "model", "described old", listOf("D"), listOf("d"), 900, described = true)
        // Newest first: the described ones, three plain ones, an older described one, the other plain ones.
        given(pools = MaterialPools(), mixes = described + plain.take(3) + olderDescribed + plain.drop(3))

        val recent = build().recentMixes

        assertEquals(
            "a described mix past the newest and a plain mix past the limit are left out",
            described.map { it.theme } + plain.take(MATERIAL_RECENT_MIXES).map { it.theme },
            recent.map { it.theme },
        )
        assertEquals(listOf("plain 1", "plain 2"), recentBlock(recent)!!.lines().drop(1).take(2).map { it.removePrefix("- ").substringBefore(" (") })
    }

    @Test
    fun `with no known server the mix log is not read`() {
        given(pools = MaterialPools(liked = listOf(candidate("kept"))))
        for (serverId in listOf(null, "", "  ")) {
            val material = build(serverId)
            assertTrue(material.recentMixes.isEmpty())
            assertEquals(1, material.tracks.size)
        }
        coVerify(exactly = 0) { dao.recentMixes(any(), any()) }
    }

    @Test
    fun `a rejected recording is not drawn under another uri`() {
        // "Not for me" was given to the deezer copy; the library copy of the same song is liked.
        given(
            pools = MaterialPools(liked = listOf(candidate("kept"), candidate("rejected"))),
            excludedKeys = setOf(trackIdentityKey("act rejected", "SONG rejected")),
        )
        assertEquals(listOf("Song kept"), build().tracks.map { it.title })
    }

    @Test
    fun `a track is not drawn when any of its credited artists is blocked`() {
        val byName = candidate("guest-by-name").copy(creditedNames = listOf("Act guest-by-name", "Blocked, Guest & Co"))
        val byUri = candidate("guest-by-uri").copy(creditedUris = listOf("library://artist/guest-by-uri", "library://artist/blocked"))
        given(
            pools = MaterialPools(liked = listOf(candidate("kept"), byName), longTerm = listOf(byUri)),
            blocked = listOf(
                BlockedArtistInfo("deezer://artist/elsewhere", "Blocked, Guest & Co", 2),
                BlockedArtistInfo("library://artist/blocked", null, 1),
            ),
        )
        assertEquals(listOf("Song kept"), build().tracks.map { it.title })
    }

    @Test
    fun `an artist with a track in the sample is not listed as unwanted for one rejected track`() {
        given(
            pools = MaterialPools(liked = listOf(candidate("kept"))),
            notForMe = listOf("ACT kept", "Other Act"),
        )
        assertEquals(listOf("Other Act"), build().dislikedArtists)
    }
}
