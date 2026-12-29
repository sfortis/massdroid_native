package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMixSelectionTest {

    private val liked = materialTrack("liked")
    private val played = materialTrack("played", MaterialSource.PLAYED)

    @Test
    fun `a reusable material track is the listener's own and needs no search`() {
        val selection = AiMixSelection(listOf(liked, played), ownCount = 2, recency())
        assertEquals(PickKind.Own(liked), selection.kindOf("own LIKED", "song liked"))
    }

    @Test
    fun `a material track that was only shown as taste is rejected`() {
        val selection = AiMixSelection(listOf(liked, played), ownCount = 2, recency())
        assertEquals(PickKind.Rejected, selection.kindOf("Own played", "Song played"))
    }

    @Test
    fun `a blocked artist and an excluded recording are rejected before any search`() {
        val selection = AiMixSelection(
            emptyList(),
            ownCount = 0,
            recency(excludedKeys = setOf(trackIdentityKey("Some Act", "Skipped Song")), blockedNames = listOf("Blocked Act")),
        )
        assertEquals(PickKind.Rejected, selection.kindOf("blocked act", "Anything"))
        assertEquals(PickKind.Rejected, selection.kindOf("Some Act", "Skipped Song"))
        assertEquals(PickKind.Unknown, selection.kindOf("Some Act", "Other Song"))
    }

    @Test
    fun `at most the allowed number of own tracks join the mix`() {
        val selection = AiMixSelection(emptyList(), ownCount = 1, recency())
        assertTrue(selection.accept(mixTrack("A", "One"), own = true))
        assertFalse(selection.accept(mixTrack("B", "Two"), own = true))
        assertTrue(selection.accept(mixTrack("B", "Two"), own = false))
    }

    @Test
    fun `one track per primary artist`() {
        val selection = AiMixSelection(emptyList(), ownCount = 0, recency())
        assertTrue(selection.accept(mixTrack("Sigur Rós", "One"), own = false))
        assertFalse(selection.accept(mixTrack("sigur ros", "Two"), own = false))
        assertTrue(selection.accept(mixTrack("Other", "Two"), own = false))
    }

    @Test
    fun `the log says which rule kept each track out`() {
        val selection = AiMixSelection(emptyList(), ownCount = 0, recency(recentUris = setOf("library://track/recent"), blockedNames = listOf("Blocked Act")))
        assertEquals("", selection.refusalSummary())
        selection.accept(mixTrack("A", "One"), own = false)
        selection.accept(mixTrack("A", "Two"), own = false)
        selection.accept(mixTrack("A", "Three"), own = false)
        selection.accept(mixTrack("B", "Recent", uri = "library://track/recent"), own = false)
        selection.accept(mixTrack("Blocked Act", "Song"), own = false)
        assertEquals("2 too many tracks of an artist, 1 in a recent mix, 1 blocked artist", selection.refusalSummary())
    }

    @Test
    fun `the same uri is not taken twice`() {
        val selection = AiMixSelection(emptyList(), ownCount = 0, recency())
        assertTrue(selection.accept(mixTrack("A", "One", uri = "library://track/1"), own = false))
        assertFalse(selection.accept(mixTrack("Z", "Else", uri = "library://track/1"), own = false))
    }

    @Test
    fun `a track that was not accepted does not use up its artist`() {
        val selection = AiMixSelection(emptyList(), ownCount = 0, recency(recentUris = setOf("library://track/recent")))
        assertFalse(selection.accept(mixTrack("A", "Recent", uri = "library://track/recent"), own = false))
        assertTrue(selection.accept(mixTrack("A", "Fresh"), own = false))
    }

    @Test
    fun `tracks of recent mixes, excluded recordings and blocked artists are rejected`() {
        val selection = AiMixSelection(
            emptyList(),
            ownCount = 0,
            recency(
                excludedKeys = setOf(trackIdentityKey("B", "Skipped")),
                recentUris = setOf("library://track/recent"),
                blockedNames = listOf("Blocked Act"),
            ),
        )
        assertFalse(selection.accept(mixTrack("A", "Recent", uri = "library://track/recent"), own = false))
        assertFalse(selection.accept(mixTrack("B", "Skipped"), own = false))
        assertFalse(selection.accept(mixTrack("Guest, Blocked Act", "Song").copy(primaryArtistName = "Guest"), own = false))
        assertTrue(selection.accept(mixTrack("C", "Fine"), own = false))
    }

    @Test
    fun `an own pick is matched by the line the prompt showed, whatever artist that line names`() {
        // The material may list a track under a featured artist (see AiMaterialRow). The model
        // echoes the sample line, so the pick still finds the track and its uri.
        val underGuest = MaterialTrack("Featured Guest", "The Song", MaterialSource.LIKED, "library://track/5", "library://artist/guest")
        val selection = AiMixSelection(listOf(underGuest), ownCount = 1, recency())
        assertEquals(PickKind.Own(underGuest), selection.kindOf("Featured Guest", "The Song"))
        assertEquals(PickKind.Unknown, selection.kindOf("Main Artist", "The Song"))
    }

    @Test
    fun `a sample track the model spelled differently is still a sample track`() {
        val selection = AiMixSelection(listOf(liked, played), ownCount = 1, recency())
        val other = MaterialTrack("Own other", "Song other", MaterialSource.LIKED, "library://track/own-other")
        val two = AiMixSelection(listOf(liked, other), ownCount = 1, recency())

        // Found by a search under the uri of a taste-only sample track: never part of the mix.
        assertFalse(selection.accept(mixTrack("Own Played Band", "Song played (Remastered)", uri = played.uri!!), own = false))
        // Found under the uri of a reusable one: it counts against the own limit.
        assertTrue(two.accept(mixTrack("Own Liked Band", "Song liked (2011)", uri = liked.uri!!), own = false))
        assertFalse(two.accept(mixTrack("Own Other Band", "Song other (2011)", uri = other.uri!!), own = false))
    }

    @Test
    fun `a same-recording note does not bring back an excluded recording`() {
        val selection = AiMixSelection(emptyList(), ownCount = 0, recency(excludedKeys = setOf(trackIdentityKey("B", "Skipped"))))
        assertEquals(PickKind.Rejected, selection.kindOf("B", "Skipped (Remastered)"))
        assertFalse(selection.accept(mixTrack("B", "Skipped - 2011 Remaster"), own = false))
        assertTrue("a live version is another recording", selection.accept(mixTrack("B", "Skipped (Live)"), own = false))
    }

    @Test
    fun `an own pick with a blocked co-credit is rejected`() {
        val withGuest = MaterialTrack(
            "Main", "Duet", MaterialSource.LIKED, "library://track/duet", "library://artist/main",
            creditedNames = listOf("Main", "Blocked Act"), creditedUris = listOf("library://artist/main", "library://artist/66"),
        )
        val track = materialMixTrack(withGuest)!!
        assertEquals("Main, Blocked Act", track.artistNames)
        assertFalse(AiMixSelection(listOf(withGuest), 1, recency(blockedNames = listOf("Blocked Act"))).accept(track, own = true))
        assertTrue(AiMixSelection(listOf(withGuest), 1, recency()).accept(track, own = true))
    }

    @Test
    fun `a sample track under another uri is still the sample track`() {
        val selection = AiMixSelection(listOf(liked, played), ownCount = 2, recency())
        val playedOnDeezer = mixTrack("Own played", "Song played", "deezer://track/9")

        assertFalse("taste only", selection.allows(playedOnDeezer))
        assertFalse(selection.accept(playedOnDeezer, own = false))
        assertTrue(selection.accept(mixTrack("Own liked", "Song liked", "deezer://track/8"), own = false))
        assertFalse("counted as own", AiMixSelection(listOf(liked), ownCount = 0, recency()).accept(mixTrack("Own liked", "Song liked", "deezer://track/8"), own = false))
    }

    @Test
    fun `an artist in the set is found under either spelling of and`() {
        val selection = AiMixSelection(emptyList(), ownCount = 0, recency())
        selection.accept(mixTrack("Simon & Garfunkel", "The Boxer"), own = false)
        assertTrue(selection.hasArtist("Simon and Garfunkel"))
    }
}
