package net.asksakis.massdroidv2.domain.recommendation.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `a bare original in brackets is the plain version, outside brackets it is part of the title`() {
        assertEquals("Raz Ohara - Nani Jan (Original)", pick("Raz Ohara", "Nani Jan", "Raz Ohara" to "Nani Jan (Original)"))
        assertEquals(plain, plainTitleKey("Teardrop [original]"))
        assertNotEquals(plain, plainTitleKey("Teardrop - Original"))
        assertNotEquals(plain, plainTitleKey("Teardrop (Original Demo)"))
    }

    @Test
    fun `part numbers are compared in one form`() {
        val listed = "Younger Brother" to "Sleepwalker Pt. 1"
        for (asked in listOf("Sleepwalker Part One", "Sleepwalker Part 1", "Sleepwalker pt 1", "Sleepwalker Pt. I", "Sleepwalker, Part 01")) {
            assertEquals(asked, "Younger Brother - Sleepwalker Pt. 1", pick("Younger Brother", asked, listed))
        }
        assertEquals("A - Song (Part Two)", pick("A", "Song Pt. 2", "A" to "Song (Part Two)"))
    }

    @Test
    fun `another part number, a longer number and a word that starts with part do not match`() {
        assertNull(pick("A", "Song Part 1", "A" to "Song Part 2"))
        assertNull(pick("A", "Song Part 1", "A" to "Song Part 11"))
        assertNull(pick("A", "Song Part 1", "A" to "Song Party"))
        assertNull(pick("A", "Song Part One", "A" to "Song"))
        assertEquals("party 1", exactTitleKey(unifyPartNumber("Party 1")))
    }

    @Test
    fun `a wrong title is still no match`() {
        assertNull(pick("A", "Vecher", "A" to "Vecher Inc"))
        assertNull(pick("A", "The Last Poem", "A" to "The Last One"))
    }

    @Test
    fun `the title without its part number is the search fallback, and null when there is none`() {
        assertEquals("Sleepwalker", titleWithoutPartNumber("Sleepwalker Part One"))
        assertEquals("Sleepwalker", titleWithoutPartNumber("Sleepwalker, Pt. 1"))
        assertEquals("Sleepwalker", titleWithoutPartNumber("Sleepwalker (Part 2)"))
        assertNull(titleWithoutPartNumber("Sleepwalker"))
        assertNull(titleWithoutPartNumber("Party"))
        assertNull(titleWithoutPartNumber("Part 1"))
    }

    @Test
    fun `a leading The in a title is ignored on both sides, and only there`() {
        val results = listOf(candidate("song", "Honeymoon Song", "Mikis Theodorakis"))
        assertEquals("song", matchPick("Mikis Theodorakis", "The Honeymoon Song", results))
        assertEquals("song", matchPick("Mikis Theodorakis", "the honeymoon song", results))
        val article = listOf(candidate("the", "The Honeymoon Song", "Mikis Theodorakis"))
        assertEquals("the", matchPick("Mikis Theodorakis", "Honeymoon Song", article))
        assertNull("only a leading The", matchPick("Mikis Theodorakis", "Honeymoon The Song", results))
        assertNull("not another article", matchPick("Mikis Theodorakis", "A Honeymoon Song", results))
        assertEquals("a title that is only The keeps it", "the", matchPick("Band", "The", listOf(candidate("the", "The", "Band"))))
    }

    @Test
    fun `a result led by the asked artist wins over one that credits the artist further down`() {
        val cover = MatchCandidate("cover", "The Honeymoon Song", listOf("RisK (Gr)", "Elias Fassos", "Mikis Theodorakis"))
        val own = MatchCandidate("own", "Honeymoon Song", listOf("Mikis Theodorakis", "Francesco Diaz"))
        assertEquals("own", matchPick("Mikis Theodorakis", "The Honeymoon Song", listOf(cover, own)))
        assertEquals("own", matchPick("Mikis Theodorakis", "The Honeymoon Song", listOf(own, cover)))
    }

    @Test
    fun `the lead wins also when its title only differs by a same-recording note`() {
        val credited = MatchCandidate("credited", "Teardrop", listOf("Elizabeth Fraser", "Massive Attack"))
        val lead = MatchCandidate("lead", "Teardrop (2006 Remaster)", listOf("Massive Attack"))
        assertEquals("lead", matchPick("Massive Attack", "Teardrop", listOf(credited, lead)))
    }

    @Test
    fun `a later credit is still taken when no result is led by the artist`() {
        val cover = MatchCandidate("cover", "The Honeymoon Song", listOf("RisK (Gr)", "Mikis Theodorakis"))
        val other = MatchCandidate("other", "Something Else", listOf("Mikis Theodorakis"))
        assertEquals("cover", matchPick("Mikis Theodorakis", "The Honeymoon Song", listOf(other, cover)))
    }

    private fun boys(vararg titles: String) = titles.map { candidate(it, it, "Sabrina") }

    @Test
    fun `a title without brackets accepts a result with a subtitle`() {
        assertEquals("Boys (Summertime Love)", matchPick("Sabrina", "Boys", boys("Boys (Summertime Love)")))
        assertEquals("Boys [Summertime Love]", matchPick("Sabrina", "Boys", boys("Boys [Summertime Love]")))
        assertEquals("Song (From the film X)", matchPick("Sabrina", "Song", boys("Song (From the film X)")))
        assertEquals(
            "a same-recording note next to the subtitle is dropped first",
            "Boys (Summertime Love) (2011 Remaster)",
            matchPick("Sabrina", "Boys", boys("Boys (Summertime Love) (2011 Remaster)")),
        )
    }

    @Test
    fun `a bracket that names another recording is still another recording`() {
        for (title in listOf(
            "Boys (Live)", "Boys (Extended Mix)", "Boys (Acoustic)", "Boys (Radio Edit)", "Boys (1987)",
            "Boys (Summertime Love) (Live)", "Boys (Remastered Live)", "Boys (Re-Recorded)", "Boys (Sped Up)",
        )) {
            assertNull(title, matchPick("Sabrina", "Boys", boys(title)))
        }
    }

    @Test
    fun `the plain title wins over a subtitle, wherever the server puts it`() {
        assertEquals("Boys", matchPick("Sabrina", "Boys", boys("Boys (Summertime Love)", "Boys")))
        assertEquals("Boys (2011 Remaster)", matchPick("Sabrina", "Boys", boys("Boys (Summertime Love)", "Boys (2011 Remaster)")))
    }

    @Test
    fun `a title with its own bracket accepts no other subtitle`() {
        assertNull(matchPick("Sabrina", "Boys (Summertime Love)", boys("Boys (Winter Love)")))
        assertNull(matchPick("Sabrina", "Boys (Summertime Love)", boys("Boys")))
    }

    @Test
    fun `a subtitle does not make another title match`() {
        assertNull(matchPick("Sabrina", "Boys", boys("Girls (Summertime Love)", "Boys Boys Boys (Summertime Love)")))
        assertNull(matchPick("Sabrina", "Boys", listOf(candidate("x", "Boys (Summertime Love)", "Sabrina Firda"))))
    }

    @Test
    fun `an artist spelled slightly differently is taken with the exact title only`() {
        val kostas = listOf(candidate("k", "Lost In The Night", "Kostas Charitodiplomenos"))
        assertEquals("k", matchArtistSpelling("Costas Charitodiplomenos", "Lost in the Night", kostas))
        assertNull("the strict match does not take it", matchPick("Costas Charitodiplomenos", "Lost in the Night", kostas))
        assertNull("not with another title", matchArtistSpelling("Costas Charitodiplomenos", "Lost", kostas))
        val marianna = listOf(candidate("m", "Talk About Love", "Marianna", "Nikos Halkousis"))
        assertEquals("m", matchArtistSpelling("Mariana", "Talk About Love", marianna))
        assertNull(
            "not with a version of the title",
            matchArtistSpelling("Costas Charitodiplomenos", "Lost in the Night", listOf(candidate("k", "Lost in the Night (2007 Remaster)", "Kostas Charitodiplomenos"))),
        )
    }

    @Test
    fun `the spelling pass reads the lead artist only`() {
        val featured = listOf(candidate("f", "Lost in the Night", "DJ Someone", "Kostas Charitodiplomenos"))
        assertNull(matchArtistSpelling("Costas Charitodiplomenos", "Lost in the Night", featured))
    }

    @Test
    fun `a letter added, dropped or a digit changed makes another artist`() {
        assertNull(matchArtistSpelling("Journey", "Faithfully", listOf(candidate("j", "Faithfully", "Journeys"))))
        assertNull(matchArtistSpelling("Blondie", "Atomic", listOf(candidate("b", "Atomic", "Blonde"))))
        assertNull(matchArtistSpelling("Gorillaz", "Feel Good Inc.", listOf(candidate("g", "Feel Good Inc.", "Gorilla"))))
        assertNull(matchArtistSpelling("The Weeknd", "Blinding Lights", listOf(candidate("w", "Blinding Lights", "The Weekend"))))
        assertNull(matchArtistSpelling("Maroon 5", "Sugar", listOf(candidate("m", "Sugar", "Maroon 6"))))
        assertNull(matchArtistSpelling("Yello", "Oh Yeah", listOf(candidate("y", "Oh Yeah", "Yellow"))))
    }

    @Test
    fun `the allowed spelling difference grows with the name`() {
        assertEquals(true, isArtistSpelling("marianna", "mariana"))
        assertEquals(true, isArtistSpelling("abcdef", "abcdex"))
        assertEquals("two letters in six characters", false, isArtistSpelling("abcdef", "abcdxy"))
        assertEquals("below six characters nothing may differ", false, isArtistSpelling("abcde", "abcdx"))
        assertEquals(true, isArtistSpelling("costas charitodiplomenos", "kostas charitodiplomenus"))
        assertEquals(false, isArtistSpelling("costas charitodiplomenos", "kostas charitodiplumenus"))
        assertEquals("a doubled letter and another letter", false, isArtistSpelling("marianna", "mariena"))
        assertEquals("the and spaces are not letters", false, isArtistSpelling("the cars", "the cats"))
        assertEquals(false, isArtistSpelling("the byrds", "the birds"))
        assertEquals("eleven letters allow one", false, isArtistSpelling("john martyn", "jahn martin"))
        assertEquals(true, isArtistSpelling("john martyn", "john martin"))
        assertEquals(false, isArtistSpelling("", ""))
    }

    @Test
    fun `a bracketed part number is another song, not a subtitle`() {
        assertNull(matchPick("Pink Floyd", "Another Brick in the Wall", listOf(candidate("p", "Another Brick in the Wall (Part 1)", "Pink Floyd"))))
        assertNull(matchPick("Pink Floyd", "Another Brick in the Wall", listOf(candidate("p", "Another Brick in the Wall (Pt. 2)", "Pink Floyd"))))
    }

    @Test
    fun `notes of another recording in other forms and languages are not subtitles`() {
        for (note in listOf("Mixed", "Remixed by Tiesto", "Edited", "Reworked", "Outtake", "En Vivo", "Ao Vivo", "En Directo",
            "Dal Vivo", "Ζωντανά", "ΖΩΝΤΑΝΑ", "Ζωντανή Ηχογράφηση", "Ορχηστρικό", "Διασκευή", "En Español", "Versão Acústica",
            "VIP", "Bootleg", "Alternate", "Originally Performed by ABBA", "Concert", "Pts. 1-5", "Parts I-V")) {
            assertNull(note, matchPick("Haris Alexiou", "Fige", listOf(candidate("h", "Fige ($note)", "Haris Alexiou"))))
        }
        assertEquals("a subtitle still passes", "s", matchPick("Sabrina", "Boys", listOf(candidate("s", "Boys (Summertime Love)", "Sabrina"))))
    }

    @Test
    fun `a guest note that names an orchestra is another recording`() {
        assertNull(matchPick("Metallica", "One", listOf(candidate("m", "One (with the San Francisco Symphony Orchestra)", "Metallica"))))
        assertEquals("m", matchPick("Massive Attack", "Teardrop", listOf(candidate("m", "Teardrop (with Elizabeth Fraser)", "Massive Attack"))))
    }

    @Test
    fun `titles that differ by accents, a leading The or a part form are the same title`() {
        assertEquals(true, isSameTitle("Το Τρένο", "Το Τρενο"))
        assertEquals(true, isSameTitle("The Honeymoon Song", "Honeymoon Song"))
        assertEquals(true, isSameTitle("Sleepwalker Part One", "Sleepwalker Pt. 1"))
        assertEquals(false, isSameTitle("Kormi Ki Alati", "Κορμί κι αλάτι"))
    }

    @Test
    fun `a version note is added unless the name already carries it as a note`() {
        assertEquals("Alive (Live)", titleWithVersion("Alive", "Live"))
        assertEquals("Live and Let Die (Live)", titleWithVersion("Live and Let Die", "Live"))
        assertEquals("Teardrop (Live)", titleWithVersion("Teardrop (Live)", "live"))
        assertEquals("Teardrop - Live", titleWithVersion("Teardrop - Live", "Live"))
        assertEquals("Teardrop", titleWithVersion("Teardrop", null))
    }

    @Test
    fun `version notes of the plain recording still pass`() {
        for (note in listOf("Original Version", "Remastered 2009 Edition", "2011 Remastered Edition")) {
            assertEquals(note, "t", matchPick("Queen", "Bicycle Race", listOf(candidate("t", "Bicycle Race ($note)", "Queen"))))
        }
    }

    @Test
    fun `a doubled letter both names share does not use up the difference`() {
        assertEquals(true, isArtistSpelling("giannis kotsiras", "yiannis kotsiras"))
        assertEquals(true, isArtistSpelling("bessy argyraki", "vessy argyraki"))
        assertEquals(false, isArtistSpelling("marianna", "mariena"))
    }

    @Test
    fun `a bracket that only begins like a part number is a subtitle`() {
        assertEquals("s", matchPick("Sabrina", "Boys", listOf(candidate("s", "Boys (Parts Unknown)", "Sabrina"))))
        assertNull(matchPick("Sabrina", "Boys", listOf(candidate("s", "Boys (Parts One and Two)", "Sabrina"))))
    }

    @Test
    fun `a transliteration may differ by its spaces alone, under the strict artist rule`() {
        val guddo = listOf(candidate("g", "Guddo Bai", "toe"))
        assertEquals("g", matchSpacedTitle("toe", "guddobai", guddo))
        assertEquals("g", matchSpacedTitle("toe", "Guddo Bai (Remastered)", listOf(candidate("g", "Guddobai", "toe"))))
        assertNull("another artist", matchSpacedTitle("Toe Jam", "guddobai", guddo))
        assertNull("the strict match keeps the spaces", matchPick("Artist", "Nowhere", listOf(candidate("n", "Now Here", "Artist"))))
    }

    @Test
    fun `a catalogue title with a note of another recording is recognised`() {
        for (title in listOf("Angel (Live)", "Teardrop - Radio Edit", "Protection (Mixed)", "Song [Acoustic Version]", "Boys (Remastered Live)", "Song - Live - 2011 Remaster")) {
            assertTrue(title, isOtherRecordingTitle(title))
        }
        for (title in listOf("Teardrop", "Live and Let Die", "Teardrop (2011 Remaster)", "Song - Remastered 2009", "Boys (Summertime Love)", "Nani Jan (Original)")) {
            assertFalse(title, isOtherRecordingTitle(title))
        }
    }
}
