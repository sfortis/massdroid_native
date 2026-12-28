package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiRepairPromptTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val kostas = RepairArtist(
        label = "1",
        name = "Kostas Charitodiplomenos",
        missedTitle = "Lost in the Night",
        tracks = listOf(
            mixTrack("Kostas Charitodiplomenos", "Lost In The Night").copy(albumName = "Lost In The Night"),
            mixTrack("Kostas Charitodiplomenos", "Vradino Banaki"),
        ),
    )
    private val vissi = RepairArtist("2", "Anna Vissi", null, listOf(mixTrack("Anna Vissi", "Autostop (Eurovision 1980)")))
    private val vissiB = RepairArtist("2b", "Anna Vissi", null, listOf(mixTrack("Anna Vissi", "Other Song")))

    @Test
    fun `a described mix gives its request, and every artist with numbered tracks and albums`() {
        val prompt = buildAiRepairPrompt(RepairContext("80s \"Greek\" disco", "Name", "Theme", listOf(mixTrack("X", "Y"))), listOf(kostas, vissi))

        assertTrue(prompt.user.contains("in their own words: \"80s Greek disco\""))
        assertFalse("a described mix lists no set", prompt.user.contains("The set so far"))
        assertTrue(prompt.user.contains("Artist 1: Kostas Charitodiplomenos (you asked for \"Lost in the Night\", which is not available)\n 1. Lost In The Night (album: Lost In The Night)\n 2. Vradino Banaki"))
        assertTrue("an artist-only line has no note", prompt.user.contains("Artist 2: Anna Vissi\n 1. Autostop (Eurovision 1980)"))
        assertTrue(prompt.user.contains("Each artist fits the set."))
        assertFalse("no rule makes an unknown track a reason to choose none", prompt.user.contains("in what style a listed track was made"))
        assertEquals(AiMixPromptText.SYSTEM, prompt.system)
    }

    @Test
    fun `a plain mix gives its name, theme and at most fifteen tracks of the set`() {
        val set = (1..20).map { mixTrack("Artist $it", "Title $it") }
        val prompt = buildAiRepairPrompt(RepairContext(null, "Afterimage Hour", "late night synths", set), listOf(vissi))

        assertTrue(prompt.user.contains("This set is called \"Afterimage Hour\": late night synths\nThe set so far:\n- Artist 1 - Title 1"))
        assertTrue(prompt.user.contains("- Artist 15 - Title 15"))
        assertFalse(prompt.user.contains("Artist 16 - Title 16"))
    }

    @Test
    fun `names from the server are cleaned before they enter the prompt`() {
        val odd = RepairArtist("1", "Act‮\nNew line", null, listOf(mixTrack("Act", "Song⁦\ttab")))
        val prompt = buildAiRepairPrompt(RepairContext(null, null, "theme", emptyList()), listOf(odd))

        assertTrue(prompt.user, prompt.user.contains("Artist 1: Act New line\n 1. Song tab"))
    }

    @Test
    fun `the answer maps labels and numbers to the listed tracks`() {
        val lines = listOf(
            """{"artist": "1", "track": 1}""",
            """{"artist": 2, "track": "1"}""",
            """{"artist": "2b", "track": null}""",
        )
        assertEquals(listOf("Lost In The Night", "Autostop (Eurovision 1980)"), parseRepairAnswer(lines, listOf(kostas, vissi, vissiB), json).map { it.name })
    }

    @Test
    fun `unknown labels, numbers out of range, repeated labels and other text are ignored`() {
        val lines = listOf(
            "Here is my answer:",
            """{"artist": "9", "track": 1}""",
            """{"artist": "1", "track": 3}""",
            """{"artist": "1", "track": 1}""",
            """[{"artist": "2B", "track": 1}, {"artist": "2", "track": 0}]""",
            """{"artist": "2", "track": 1}""",
            "```",
        )
        assertEquals("a later line for a label already answered is ignored", listOf("Other Song"), parseRepairAnswer(lines, listOf(kostas, vissi, vissiB), json).map { it.name })
    }

    @Test
    fun `an answer that repeats the heading or the name of an artist is read`() {
        fun chosen(artist: String, listed: List<RepairArtist> = listOf(kostas, vissi)) =
            parseRepairAnswer(listOf("""{"artist": "$artist", "track": 1}"""), listed, json).map { it.name }

        val vissiTrack = listOf("Autostop (Eurovision 1980)")
        assertEquals(vissiTrack, chosen("Artist 2"))
        assertEquals(vissiTrack, chosen("artist 2: Anna Vissi"))
        assertEquals(vissiTrack, chosen("2: Anna Vissi"))
        assertEquals(vissiTrack, chosen("Anna Vissi"))
        assertEquals("a listed label wins over a name", vissiTrack, chosen("2", listOf(RepairArtist("1", "2", null, kostas.tracks), vissi)))
        assertEquals("a name two artists share", emptyList<String>(), chosen("Anna Vissi", listOf(vissi, vissi.copy(label = "2b"))))
        assertEquals(emptyList<String>(), chosen("Artist 9"))
    }

    @Test
    fun `the counts tell a refused artist from an answer that is not read`() {
        val lines = listOf(
            """{"artist": "1", "track": null}""",
            """{"artist": 2, "track": 1}""",
            """{"artist": "Somebody Else", "track": 1}""",
            "Here is my answer:",
        )
        assertEquals("4 lines, 3 read, 1 for an unknown artist, 1 with no track <\"Somebody Else\">", describeRepairAnswer(lines, listOf(kostas, vissi), json))
    }

    @Test
    fun `a plain mix header holds only the parts the answer gave`() {
        fun header(name: String?, theme: String?, set: List<net.asksakis.massdroidv2.domain.model.Track> = emptyList()) =
            buildAiRepairPrompt(RepairContext(null, name, theme, set), listOf(vissi)).user.substringBefore("\n\n")

        assertEquals("This set is called \"Night\".", header("Night", null))
        assertEquals("This set is about: late synths", header(null, "late synths"))
        assertEquals("This set is called \"A {theme} B\": dusk", header("A {theme} B", "dusk"))
        assertEquals("The set so far:\n- X - Y", header(null, null, listOf(mixTrack("X", "Y"))))
        assertFalse(buildAiRepairPrompt(RepairContext(null, null, null, emptyList()), listOf(vissi)).user.startsWith("\n"))
    }
}
