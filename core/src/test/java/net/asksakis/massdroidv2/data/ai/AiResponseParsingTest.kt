package net.asksakis.massdroidv2.data.ai

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiResponseParsingTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `OpenAI model list gives the ids in order`() {
        val body = """{"object":"list","data":[
            {"id":"gpt-b","object":"model","created":1,"owned_by":"openai"},
            {"id":"gpt-a","object":"model","created":2,"owned_by":"system"}]}"""
        assertEquals(listOf(AiModel("gpt-b"), AiModel("gpt-a")), parseModelList(body, json))
    }

    @Test
    fun `OpenRouter model list keeps name and supported parameters`() {
        val body = """{"data":[{"id":"vendor/model","name":"Vendor: Model","context_length":1000,
            "supported_parameters":["reasoning","temperature"],"pricing":{"prompt":"0.1"}}]}"""
        assertEquals(
            listOf(AiModel("vendor/model", "Vendor: Model", listOf("reasoning", "temperature"))),
            parseModelList(body, json),
        )
    }

    @Test
    fun `entries without a usable id are skipped`() {
        val body = """{"data":[{"name":"no id"},{"id":""},{"id":7},"text",{"id":"ok"}]}"""
        assertEquals(listOf(AiModel("ok")), parseModelList(body, json))
    }

    @Test
    fun `a body that is not a model list reads as null`() {
        assertNull(parseModelList("<html>login</html>", json))
        assertNull(parseModelList("""{"models":[]}""", json))
        assertNull(parseModelList("""{"data":{"id":"x"}}""", json))
        assertEquals(emptyList<AiModel>(), parseModelList("""{"data":[]}""", json))
    }

    @Test
    fun `provider message is read from both error shapes`() {
        val nested = """{"error":{"message":"Unsupported value: 'minimal'","code":"unsupported_value"}}"""
        assertEquals("Unsupported value: 'minimal'", parseProviderMessage(nested, json, null))
        assertEquals("model not found", parseProviderMessage("""{"error":"model not found"}""", json, null))
        assertNull(parseProviderMessage("Bad Gateway", json, null))
        assertNull(parseProviderMessage("""{"error":{"code":1}}""", json, null))
    }

    @Test
    fun `provider message never carries the key and is capped`() {
        val body = """{"error":{"message":"Incorrect API key provided: sk-secret-123."}}"""
        assertEquals("Incorrect API key provided: ***.", parseProviderMessage(body, json, "sk-secret-123"))
        val long = """{"error":{"message":"${"x".repeat(1000)}"}}"""
        assertEquals(300, parseProviderMessage(long, json, null)?.length)
    }

    @Test
    fun `stream line with content is a delta`() {
        val line = """data: {"id":"c1","choices":[{"index":0,"delta":{"content":"Artist"},"finish_reason":null}]}"""
        assertEquals(ChatStreamEvent.Delta("Artist"), parseChatStreamLine(line, json, null))
        val noSpace = """data:{"choices":[{"delta":{"content":"\n"}}]}"""
        assertEquals(ChatStreamEvent.Delta("\n"), parseChatStreamLine(noSpace, json, null))
    }

    @Test
    fun `stream lines without text are ignored`() {
        val ignored = listOf(
            "",
            ": OPENROUTER PROCESSING",
            "event: message",
            """data: {"choices":[{"delta":{"role":"assistant"}}]}""",
            """data: {"choices":[{"delta":{"content":null}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""",
            """data: {"choices":[],"usage":{"total_tokens":5}}""",
            "data: not json",
        )
        for (line in ignored) assertEquals(line, ChatStreamEvent.Ignored, parseChatStreamLine(line, json, null))
    }

    @Test
    fun `stream end and stream error are told apart`() {
        assertEquals(ChatStreamEvent.Done, parseChatStreamLine("data: [DONE]", json, null))
        val error = """data: {"error":{"message":"rate limited for sk-1","code":429}}"""
        assertEquals(ChatStreamEvent.Failed("rate limited for ***"), parseChatStreamLine(error, json, "sk-1"))
    }

    @Test
    fun `a line is given out when its newline arrives`() {
        val lines = TextLineAssembler()
        assertEquals(emptyList<String>(), lines.append("Artist A"))
        assertEquals(emptyList<String>(), lines.append(" - Title"))
        assertEquals(listOf("Artist A - Title One"), lines.append(" One\nArtist"))
        assertEquals(listOf("Artist B - Two", "Artist C - Three"), lines.append(" B - Two\nArtist C - Three\n"))
        assertNull(lines.finish())
    }

    @Test
    fun `the last line is given out at the end without a newline`() {
        val lines = TextLineAssembler()
        assertEquals(listOf("first"), lines.append("first\nlast"))
        assertEquals("last", lines.finish())
        assertNull(lines.finish())
    }

    @Test
    fun `blank lines and carriage returns are dropped`() {
        val lines = TextLineAssembler()
        assertEquals(listOf("one", "two"), lines.append("\n\none\r\n   \n\ntwo\r\n"))
        lines.append("  \r")
        assertNull(lines.finish())
    }

    @Test
    fun `a model id that is listed twice is kept once`() {
        val models = parseModelList("""{"data":[{"id":"a"},{"id":"b"},{"id":"a","name":"again"}]}""", json)
        assertEquals(listOf(AiModel("a"), AiModel("b")), models)
    }

    @Test
    fun `a null error field in a chunk is not an error`() {
        val line = """data: {"error":null,"choices":[{"delta":{"content":"x"}}]}"""
        assertEquals(ChatStreamEvent.Delta("x"), parseChatStreamLine(line, json, null))
    }

    @Test
    fun `a line beyond the length limit is dropped whole and the next line is given out`() {
        val lines = TextLineAssembler()
        val piece = "x".repeat(1_000)
        val given = (1..6).flatMap { lines.append(piece) } + lines.append("tail of it\nnext line\nlast")
        assertEquals(listOf("next line"), given)
        assertEquals("last", lines.finish())
    }

    @Test
    fun `an overlong line that never ends gives out nothing`() {
        val lines = TextLineAssembler()
        repeat(6) { assertEquals(emptyList<String>(), lines.append("x".repeat(1_000))) }
        assertEquals(null, lines.finish())
    }

    @Test
    fun `OpenRouter entries give what the model puts out, when the list says so`() {
        val body = """{"data":[
            {"id":"vendor/chat","architecture":{"modality":"text->text","input_modalities":["text","image"],"output_modalities":["text"]}},
            {"id":"vendor/painter","architecture":{"output_modalities":["image", 7]}},
            {"id":"vendor/silent","architecture":{"output_modalities":[]}},
            {"id":"vendor/plain"},
            {"id":"vendor/odd","architecture":"text"}]}"""
        val models = parseModelList(body, json)!!
        assertEquals(listOf("text"), models[0].outputModalities)
        assertEquals(listOf("image"), models[1].outputModalities)
        assertEquals(emptyList<String>(), models[2].outputModalities)
        assertNull(models[3].outputModalities)
        assertNull(models[4].outputModalities)
    }
}
