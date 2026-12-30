package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiMixResponseParserTest {

    private val json = Json { ignoreUnknownKeys = true }
    private fun parse(line: String) = parseAiMixLine(line, json)

    @Test
    fun `a track line gives the artist and the title`() {
        val line = """{"artist": "Boards of Canada", "title": "Roygbiv"}"""
        assertEquals(AiMixLine.Pick("Boards of Canada", "Roygbiv"), parse(line))
    }

    @Test
    fun `a theme line gives the theme`() {
        assertEquals(AiMixLine.Header(null, "late night synths"), parse("""{"theme": "late night synths"}"""))
    }

    @Test
    fun `a line with a track and a theme is the track`() {
        assertEquals(AiMixLine.Pick("A", "B"), parse("""{"theme": "x", "artist": "A", "title": "B"}"""))
    }

    @Test
    fun `array punctuation and spaces around an object are accepted`() {
        assertEquals(AiMixLine.Pick("A", "B"), parse("""  {"artist":"A","title":"B"},  """))
    }

    @Test
    fun `line breaks and runs of spaces inside a value become one space`() {
        assertEquals(AiMixLine.Pick("A B", "C"), parse("""{"artist":"A \n  B","title":" C "}"""))
    }

    @Test
    fun `everything that is not a complete object is ignored`() {
        val lines = listOf("", "```json", "```", "[", "]", "Here is your set:", """{"artist": "A", "title": """, "{not json}")
        for (line in lines) assertNull(line, parse(line))
    }

    @Test
    fun `an object without both names is ignored`() {
        // An artist alone is an artist-only line, which only a described mix keeps.
        assertEquals(AiMixLine.ArtistOnly("A"), parse("""{"artist": "A"}"""))
        assertNull(parse("""{"artist": "A", "title": ""}"""))
        assertNull(parse("""{"artist": "A", "title": 7}"""))
        assertNull(parse("""{"artist": ["A"], "title": "B"}"""))
        assertNull(parse("""{"artist": "A", "title": null}"""))
    }

    @Test
    fun `an overlong value is not a track`() {
        assertNull(parse("""{"artist": "A", "title": "${"x".repeat(201)}"}"""))
    }

    private fun parseAll(line: String) = parseAiMixLines(line, json)

    @Test
    fun `the brackets of an array spread over lines are accepted`() {
        assertEquals(AiMixLine.Pick("A", "B"), parse("""[{"artist":"A","title":"B"},"""))
        assertEquals(AiMixLine.Pick("A", "B"), parse("""{"artist":"A","title":"B"}]"""))
        assertEquals(AiMixLine.Pick("A", "B"), parse("""[ {"artist":"A","title":"B"} ],"""))
    }

    @Test
    fun `a whole array on one line gives every object in order`() {
        val line = """[{"theme": "dusk"}, {"artist":"A","title":"B"}, "prose", {"artist":"C","title":"D"}, {"x": 1}]"""
        assertEquals(listOf(AiMixLine.Header(null, "dusk"), AiMixLine.Pick("A", "B"), AiMixLine.Pick("C", "D")), parseAll(line))
    }

    @Test
    fun `a single object and a line of prose go through the list reader unchanged`() {
        assertEquals(listOf(AiMixLine.Pick("A", "B")), parseAll("""{"artist":"A","title":"B"},"""))
        assertEquals(emptyList<AiMixLine>(), parseAll("Here is your set:"))
        assertEquals(emptyList<AiMixLine>(), parseAll("[not json]"))
    }

    @Test
    fun `the own mark the model copied from the sample is removed from the title`() {
        assertEquals(AiMixLine.Pick("A", "B"), parse("""{"artist":"A","title":"B [own]"}"""))
        assertEquals(AiMixLine.Pick("A", "B"), parse("""{"artist":"A","title":"B [OWN] "}"""))
        assertEquals(AiMixLine.Pick("A", "B [own] live"), parse("""{"artist":"A","title":"B [own] live"}"""))
        assertNull(parse("""{"artist":"A","title":"[own]"}"""))
    }

    @Test
    fun `the first line gives the name and the theme, and either may be missing`() {
        assertEquals(AiMixLine.Header("Night Drive", "late night synths"), parse("""{"name": "Night Drive", "theme": "late night synths"}"""))
        assertEquals(AiMixLine.Header("Night Drive", null), parse("""{"name": "Night Drive"}"""))
        assertEquals(AiMixLine.Header(null, "late night synths"), parse("""{"theme": "late night synths", "note": "hello"}"""))
    }

    @Test
    fun `the name is cut to 40 characters and the theme to 60`() {
        val header = parse("""{"name": "${"n".repeat(70)}", "theme": "${"t".repeat(90)}"}""") as AiMixLine.Header
        assertEquals(40, header.name?.length)
        assertEquals(60, header.theme?.length)
    }

    @Test
    fun `only a true refused field is a refusal`() {
        assertEquals(AiMixLine.Refused, parse("""{"refused": true}"""))
        assertEquals(AiMixLine.Refused, parse("""{"refused": true, "reason": "I cannot answer questions"}"""))
        assertNull(parse("""{"refused": false}"""))
        assertNull(parse("""{"refused": "true"}"""))
        assertNull(parse("""{"answer": "The capital of France is Paris"}"""))
        assertNull(parse("The capital of France is Paris."))
    }

    @Test
    fun `a track line with a refused field is the track`() {
        assertEquals(AiMixLine.Pick("A", "B"), parse("""{"artist": "A", "title": "B", "refused": true}"""))
    }

    @Test
    fun `an alt title is read, and dropped when blank or the same title`() {
        assertEquals(
            AiMixLine.Pick("Bessy Argyraki", "Κορμί κι αλάτι", "Kormi Ki Alati"),
            parseAiMixLine("""{"artist": "Bessy Argyraki", "title": "Κορμί κι αλάτι", "alt_title": "Kormi Ki Alati"}""", Json),
        )
        assertEquals(
            AiMixLine.Pick("A", "Song", null),
            parseAiMixLine("""{"artist": "A", "title": "Song", "alt_title": "  "}""", Json),
        )
        assertEquals(
            AiMixLine.Pick("A", "Song", null),
            parseAiMixLine("""{"artist": "A", "title": "Song", "alt_title": "song"}""", Json),
        )
        assertEquals(
            AiMixLine.Pick("A", "Song", null),
            parseAiMixLine("""{"artist": "A", "title": "Song", "alt_title": 7}""", Json),
        )
    }

    @Test
    fun `a name loses invisible characters, and an alt title that is the same title is dropped`() {
        val header = parseAiMixLine("""{"name": "Night\u202E Drive\u200F", "theme": "x"}""", json) as AiMixLine.Header
        assertEquals("Night Drive", header.name)
        val pick = parseAiMixLine("""{"artist": "A", "title": "Το Τρένο", "alt_title": "Το Τρενο"}""", json) as AiMixLine.Pick
        assertEquals(null, pick.altTitle)
    }

    @Test
    fun `a joiner in a pick title is kept, and tag characters are removed`() {
        val pick = parseAiMixLine("""{"artist": "A", "title": "می\u200Cخواهم\uDB40\uDC41"}""", json) as AiMixLine.Pick
        assertEquals("می\u200Cخواهم", pick.title)
    }

    @Test
    fun `a line with an artist and no title is an artist-only line`() {
        assertEquals(AiMixLine.ArtistOnly("Anna Vissi"), parseAiMixLine("""{"artist": "Anna Vissi"}""", json))
        assertEquals("an empty title is no artist-only line", null, parseAiMixLine("""{"artist": "Anna Vissi", "title": ""}""", json))
        assertEquals(AiMixLine.Header("Night", null), parseAiMixLine("""{"artist": "X", "name": "Night"}""", json))
    }

    @Test
    fun `the first line may carry the length the request asks for`() {
        assertEquals(AiMixLine.Header("Dinner", null, 32), parse("""{"name": "Dinner", "tracks": 32}"""))
        assertEquals(AiMixLine.Header("Dinner", null, 32), parse("""{"name": "Dinner", "tracks": "32"}"""))
        assertEquals(AiMixLine.Header("Dinner", null, null), parse("""{"name": "Dinner", "tracks": "two hours"}"""))
        assertEquals(AiMixLine.Header("Dinner", null, null), parse("""{"name": "Dinner", "tracks": 0}"""))
        assertEquals(AiMixLine.Header("Dinner", null, minutes = 30), parse("""{"name": "Dinner", "minutes": 30}"""))
    }
}
