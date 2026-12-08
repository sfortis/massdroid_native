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
        assertEquals(AiMixLine.Theme("late night synths"), parse("""{"theme": "late night synths"}"""))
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
        assertNull(parse("""{"artist": "A"}"""))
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
        assertEquals(listOf(AiMixLine.Theme("dusk"), AiMixLine.Pick("A", "B"), AiMixLine.Pick("C", "D")), parseAll(line))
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
}
