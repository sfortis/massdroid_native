package net.asksakis.massdroidv2.domain.recommendation.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiTrackMatchTest {

    private val plain = plainTitleKey("Teardrop")

    @Test
    fun `featuring notes are dropped`() {
        val titles = listOf(
            "Teardrop (feat. Liz Fraser)", "Teardrop [ft. Liz Fraser]", "Teardrop featuring Liz Fraser", "Teardrop feat Liz Fraser",
        )
        for (title in titles) assertEquals(title, plain, plainTitleKey(title))
    }

    @Test
    fun `remaster notes are dropped`() {
        val titles = listOf(
            "Teardrop (Remastered)", "Teardrop - Remastered 2011", "Teardrop (2011 Remaster)",
            "Teardrop - 2019 Digital Remaster", "Teardrop [Remastered 2006 Version]",
        )
        for (title in titles) assertEquals(title, plain, plainTitleKey(title))
    }

    @Test
    fun `original mix is dropped`() {
        assertEquals(plain, plainTitleKey("Teardrop (Original Mix)"))
        assertEquals(plain, plainTitleKey("Teardrop - Original Mix"))
    }

    @Test
    fun `album version is dropped`() {
        assertEquals(plain, plainTitleKey("Teardrop (Album Version)"))
    }

    @Test
    fun `single version is dropped`() {
        assertEquals(plain, plainTitleKey("Teardrop - Single Version"))
    }

    @Test
    fun `several notes are all dropped`() {
        assertEquals(plain, plainTitleKey("Teardrop (feat. Liz Fraser) - Remastered 2011"))
    }

    @Test
    fun `other versions stay a different track`() {
        val others = listOf(
            "Teardrop (Live)", "Teardrop - Live at Glastonbury", "Teardrop (Mad Professor Remix)", "Teardrop (Acoustic)",
            "Teardrop (Instrumental)", "Teardrop (Dub)", "Teardrop (Radio Edit)", "Teardrop - Radio Edit", "Teardrop (Extended Mix)",
        )
        for (title in others) assertNotEquals(title, plain, plainTitleKey(title))
    }

    @Test
    fun `a title that is itself in brackets or has a dash keeps its words`() {
        assertEquals(exactTitleKey("Anti-Hero"), plainTitleKey("Anti-Hero"))
        assertEquals(exactTitleKey("(Don't Fear) The Reaper"), plainTitleKey("(Don't Fear) The Reaper"))
        assertEquals(exactTitleKey("Song - Part 2"), plainTitleKey("Song - Part 2"))
    }

    private fun candidate(id: String, title: String, vararg artists: String) = MatchCandidate(id, title, artists.toList())

    @Test
    fun `the plain version wins over a labelled one that comes first`() {
        val results = listOf(
            candidate("remaster", "Teardrop - Remastered 2011", "Massive Attack"),
            candidate("plain", "Teardrop", "Massive Attack"),
        )
        assertEquals("plain", matchPick("Massive Attack", "Teardrop", results))
    }

    @Test
    fun `a labelled version is taken when there is no plain one, in server order`() {
        val results = listOf(
            candidate("live", "Teardrop (Live)", "Massive Attack"),
            candidate("remaster", "Teardrop (2011 Remaster)", "Massive Attack"),
            candidate("album", "Teardrop (Album Version)", "Massive Attack"),
        )
        assertEquals("remaster", matchPick("Massive Attack", "Teardrop", results))
    }

    @Test
    fun `the artist must be one of the credited artists`() {
        val results = listOf(
            candidate("cover", "Teardrop", "José González"),
            candidate("credited", "Teardrop", "Elizabeth Fraser", "Massive Attack"),
        )
        assertEquals("credited", matchPick("massive attack", "Teardrop", results))
        assertEquals("cover", matchPick("Jose Gonzalez", "Teardrop", results))
        assertNull(matchPick("Newton Faulkner", "Teardrop", results))
    }

    @Test
    fun `only other versions gives no match`() {
        val results = listOf(
            candidate("live", "Teardrop (Live)", "Massive Attack"),
            candidate("remix", "Teardrop (Remix)", "Massive Attack"),
        )
        assertNull(matchPick("Massive Attack", "Teardrop", results))
    }

    @Test
    fun `a pick that names a version matches that version only`() {
        val results = listOf(candidate("plain", "Teardrop", "Massive Attack"), candidate("live", "Teardrop (Live)", "Massive Attack"))
        assertEquals("live", matchPick("Massive Attack", "Teardrop (Live)", results))
    }

    @Test
    fun `blank names match nothing`() {
        assertNull(matchPick(" ", "Teardrop", listOf(candidate("x", "Teardrop", " "))))
        assertNull(matchPick("Massive Attack", "(Remastered)", listOf(candidate("x", "", "Massive Attack"))))
    }

    private fun pick(artist: String, title: String, vararg results: Pair<String, String>) =
        matchPick(artist, title, results.map { (a, t) -> MatchCandidate("$a - $t", t, listOf(a)) })

    @Test
    fun `accents in a title do not matter, in either direction`() {
        assertEquals("Sigur Rós - Hoppípolla", pick("Sigur Ros", "Hoppipolla", "Sigur Rós" to "Hoppípolla"))
        assertEquals("Sigur Ros - Hoppipolla", pick("Sigur Rós", "Hoppípolla", "Sigur Ros" to "Hoppipolla"))
    }

    @Test
    fun `and, the ampersand and the plus sign are one word, in artists and in titles`() {
        val plusAct = "Florence + The Machine" to "You & Me"
        assertEquals("Florence + The Machine - You & Me", pick("Florence and the Machine", "You and Me", plusAct))
        assertEquals("Florence & The Machine - Song", pick("Florence + the Machine", "Song", "Florence & The Machine" to "Song"))
        assertNull(pick("Florence and the Machine", "Song", "Florence Welch" to "Song"))
    }

    @Test
    fun `a guest credited as with in brackets is dropped, a title that ends in with is kept`() {
        assertEquals(plain, plainTitleKey("Teardrop (with Liz Fraser)"))
        assertEquals(plain, plainTitleKey("Teardrop [With Liz Fraser]"))
        assertNotEquals(plainTitleKey("Dancing"), plainTitleKey("Dancing - With Myself"))
    }
}
