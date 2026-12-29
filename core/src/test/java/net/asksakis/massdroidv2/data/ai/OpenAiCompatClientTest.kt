package net.asksakis.massdroidv2.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * MockWebServer speaks plain HTTP on 127.0.0.1, which the client allows only without a key. The
 * requests here therefore carry none. What a key adds is covered without a server: the header by
 * [aiRequest], the refusal by [resolveAiEndpoint], the redaction by the parsing tests.
 */
class OpenAiCompatClientTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val server = MockWebServer()
    private val client = OpenAiCompatClient(OkHttpClient(), json)

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.shutdown()

    private fun connection(key: String? = null, preset: AiProviderPreset = AiProviderPreset.OPENAI) =
        AiConnection(preset, "http://127.0.0.1:${server.port}/v1/", key)

    private fun sse(vararg contents: String, done: Boolean = true): MockResponse {
        val body = buildString {
            for (content in contents) {
                val escaped = content.replace("\n", "\\n")
                append("data: {\"choices\":[{\"delta\":{\"content\":\"").append(escaped).append("\"}}]}\n\n")
            }
            if (done) append("data: [DONE]\n\n")
        }
        return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
    }

    private suspend fun streamError(connection: AiConnection, request: AiTextRequest = AiTextRequest("m", "hi")): AiError =
        try {
            client.streamText(connection, request).toList()
            fail("the stream should have failed")
            error("unreachable")
        } catch (e: AiClientException) {
            e.error
        }

    @Test
    fun `model list is read from base plus models`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"a"},{"id":"b"}]}"""))
        val result = client.listModels(connection())
        assertEquals(AiResult.Success(listOf(AiModel("a"), AiModel("b"))), result)
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/models", recorded.path)
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun `the key is a bearer header on https and is never built for http`() {
        val https = aiRequest("https://api.example/v1/models".toHttpUrl(), "sk-test").build()
        assertEquals("Bearer sk-test", https.header("Authorization"))
        val http = aiRequest("http://192.168.1.10:11434/v1/models".toHttpUrl(), "sk-test").build()
        assertNull(http.header("Authorization"))
        assertNull(aiRequest("https://api.example/v1/models".toHttpUrl(), null).build().header("Authorization"))
    }

    @Test
    fun `a key with a plain http address is refused before any request, also on a private host`() = runBlocking {
        val withKey = connection(key = "sk-test")
        assertEquals(AiResult.Failure(AiError.KeyOverHttp), client.listModels(withKey))
        assertEquals(AiError.KeyOverHttp, streamError(withKey))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a blank key counts as no key`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))
        assertEquals(AiResult.Success(emptyList<AiModel>()), client.listModels(connection(key = "  ")))
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `a key that cannot be a header is refused and does not crash`() = runBlocking {
        for (bad in listOf("sk-te​st", "sk-κλειδί", "sk te st")) {
            val connection = AiConnection(AiProviderPreset.OPENAI, "https://api.example/v1", bad)
            assertEquals(bad, AiResult.Failure(AiError.InvalidKey), client.listModels(connection))
            assertEquals(bad, AiError.InvalidKey, streamError(connection))
        }
    }

    @Test
    fun `model list failures are typed`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Incorrect API key"}}"""))
        assertEquals(AiResult.Failure(AiError.Http(401, "Incorrect API key")), client.listModels(connection()))

        server.enqueue(MockResponse().setBody("<html></html>"))
        assertEquals(AiResult.Failure(AiError.Malformed), client.listModels(connection()))
    }

    @Test
    fun `a model list beyond the size limit is not read`() = runBlocking {
        val entry = """{"id":"model-${"x".repeat(1000)}"},"""
        val huge = """{"data":[""" + entry.repeat(2200) + """{"id":"last"}]}"""
        assertTrue(huge.length > 2 * 1024 * 1024)
        server.enqueue(MockResponse().setBody(huge))
        assertEquals(AiResult.Failure(AiError.Malformed), client.listModels(connection()))
    }

    @Test
    fun `a long error body is cut, not read whole`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("x".repeat(200_000)))
        assertEquals(AiResult.Failure(AiError.Http(500, null)), client.listModels(connection()))
    }

    @Test
    fun `cancelling the caller ends a model list call that waits for the server`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val caller = launch(Dispatchers.Default) { client.listModels(connection()) }
        withContext(Dispatchers.IO) { server.takeRequest() }
        withTimeout(10_000) { caller.cancelAndJoin() }
        assertTrue(caller.isCancelled)
    }

    @Test
    fun `a server that cannot be reached is a network error`() = runBlocking {
        // A port nothing listens on: the connection is refused, whatever OkHttp retries.
        val closedPort = MockWebServer().run { start(); port.also { shutdown() } }
        val unreachable = AiConnection(AiProviderPreset.CUSTOM, "http://127.0.0.1:$closedPort/v1", null)
        val result = client.listModels(unreachable)
        assertTrue(result.toString(), result is AiResult.Failure && result.error is AiError.Network)
        assertTrue(streamError(unreachable) is AiError.Network)
    }

    @Test
    fun `plain http to a public host is refused before any request`() = runBlocking {
        for (key in listOf("sk-test", null)) {
            val public = AiConnection(AiProviderPreset.CUSTOM, "http://example.com/v1", key)
            assertEquals(AiResult.Failure(AiError.InsecureUrl), client.listModels(public))
            assertEquals(AiError.InsecureUrl, streamError(public))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an unusable address is refused`() = runBlocking {
        for (bad in listOf("", "   ", "not a url", "ftp://host/v1")) {
            val connection = AiConnection(AiProviderPreset.CUSTOM, bad, null)
            assertEquals(bad, AiResult.Failure(AiError.InvalidUrl), client.listModels(connection))
            assertEquals(bad, AiError.InvalidUrl, streamError(connection))
        }
    }

    @Test
    fun `which addresses may be used, with and without a key`() {
        val https = resolveAiEndpoint("https://openrouter.ai/api/v1", "chat/completions", hasKey = true) as AiEndpoint.Ok
        assertEquals("https://openrouter.ai/api/v1/chat/completions", https.url.toString())
        val local = resolveAiEndpoint(" http://192.168.1.10:11434/v1/ ", "models", hasKey = false) as AiEndpoint.Ok
        assertEquals("http://192.168.1.10:11434/v1/models", local.url.toString())
        for (privateHost in listOf("http://192.168.1.10:11434/v1", "http://ollama.lan/v1", "http://localhost:1234/v1")) {
            assertEquals(privateHost, AiEndpoint.Rejected(AiError.KeyOverHttp), resolveAiEndpoint(privateHost, "models", hasKey = true))
        }
        assertEquals(AiEndpoint.Rejected(AiError.InsecureUrl), resolveAiEndpoint("http://8.8.8.8/v1", "models", hasKey = false))
        assertEquals(AiEndpoint.Rejected(AiError.InsecureUrl), resolveAiEndpoint("http://8.8.8.8/v1", "models", hasKey = true))
    }

    @Test
    fun `two addresses name the same server by scheme, host and port`() {
        assertTrue(sameAiServer("https://one.example/v1", " https://ONE.example:443/api/v1/ "))
        assertFalse(sameAiServer("https://one.example/v1", "http://one.example/v1"))
        assertFalse(sameAiServer("https://one.example/v1", "https://one.example:8443/v1"))
        assertFalse(sameAiServer("https://one.example/v1", "https://two.example/v1"))
        assertFalse(sameAiServer("", ""))
    }

    @Test
    fun `a redirect is not followed`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:${server.port}/elsewhere"))
        assertEquals(AiResult.Failure(AiError.Http(302, null)), client.listModels(connection()))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `stream gives out lines as they complete and the last one without a newline`() = runBlocking {
        server.enqueue(sse("Artist A - ", "One\nArtist B", " - Two\n\n", "Artist C - Three"))
        val lines = client.streamText(connection(), AiTextRequest("m", "hi")).toList()
        assertEquals(listOf("Artist A - One", "Artist B - Two", "Artist C - Three"), lines)
    }

    @Test
    fun `stream that ends without the done marker still gives out its last line`() = runBlocking {
        server.enqueue(sse("one\ntwo", done = false))
        assertEquals(listOf("one", "two"), client.streamText(connection(), AiTextRequest("m", "hi")).toList())
    }

    @Test
    fun `stream request is a chat completions post with the preset's reasoning form`() = runBlocking {
        server.enqueue(sse("x"))
        server.enqueue(sse("x"))
        server.enqueue(sse("x"))
        val low = AiTextRequest("the-model", "hi", effort = AiReasoningEffort.LOW)
        client.streamText(connection(), low).toList()
        client.streamText(connection(preset = AiProviderPreset.OPENROUTER), low).toList()
        client.streamText(connection(), low.copy(effort = AiReasoningEffort.PROVIDER_DEFAULT)).toList()

        val flat = server.takeRequest()
        assertEquals("POST", flat.method)
        assertEquals("/v1/chat/completions", flat.path)
        val flatBody = json.parseToJsonElement(flat.body.readUtf8()).jsonObject
        assertEquals("the-model", flatBody.getValue("model").jsonPrimitive.content)
        assertEquals("low", flatBody.getValue("reasoning_effort").jsonPrimitive.content)

        val nested = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("low", nested.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)

        val none = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertFalse(none.containsKey("reasoning_effort"))
        assertFalse(none.containsKey("reasoning"))
    }

    @Test
    fun `stream http error carries the provider message`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"Unsupported value: 'minimal'","code":"unsupported_value"}}"""),
        )
        assertEquals(AiError.Http(400, "Unsupported value: 'minimal'"), streamError(connection()))
    }

    @Test
    fun `a 200 answer that is a json error and no event stream carries the provider message`() = runBlocking {
        server.enqueue(MockResponse().setBody("{\n  \"error\": {\n    \"message\": \"model not loaded\"\n  }\n}"))
        assertEquals(AiError.Http(200, "model not loaded"), streamError(connection()))
        server.enqueue(MockResponse().setBody("<html>gateway</html>"))
        assertEquals(AiError.Malformed, streamError(connection()))
    }

    @Test
    fun `an event stream line beyond the size limit fails the stream`() = runBlocking {
        server.enqueue(MockResponse().setBody("data: " + "x".repeat(100_000) + "\n\n"))
        assertEquals(AiError.Malformed, streamError(connection()))
    }

    @Test
    fun `a stream that never ends is cut at the size limit`() = runBlocking {
        val comment = ": " + "x".repeat(60_000) + "\n"
        server.enqueue(MockResponse().setBody("data: {}\n" + comment.repeat(300)))
        assertEquals(AiError.Malformed, streamError(connection()))
    }

    @Test
    fun `an error inside the stream fails it after the lines before it`() = runBlocking {
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"one\\n\"}}]}\n\n" +
            "data: {\"error\":{\"message\":\"overloaded\"}}\n\n"
        server.enqueue(MockResponse().setBody(body))
        val seen = mutableListOf<String>()
        val error = try {
            client.streamText(connection(), AiTextRequest("m", "hi")).collect { seen += it }
            null
        } catch (e: AiClientException) {
            e.error
        }
        assertEquals(listOf("one"), seen)
        assertEquals(AiError.Http(200, "overloaded"), error)
    }

    @Test
    fun `a dropped connection is a network error`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(streamError(connection()) is AiError.Network)
    }

    @Test
    fun `cancelling the collector ends a call that is waiting for the server`() = runBlocking {
        // The server takes the request and never answers. Without the cancel the call would sit
        // until the read timeout, which is two minutes.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val collector = launch(Dispatchers.Default) { client.streamText(connection(), AiTextRequest("m", "hi")).collect {} }
        withContext(Dispatchers.IO) { server.takeRequest() }
        withTimeout(10_000) { collector.cancelAndJoin() }
        assertTrue(collector.isCancelled)
    }

    @Test
    fun `neither a connection nor an error prints the key`() {
        val key = "sk-secret-value"
        assertFalse(AiConnection(AiProviderPreset.OPENAI, "https://api.example/v1", key).toString().contains(key))
        // A provider that quotes the rejected key in its error body.
        val echoed = parseProviderMessage("""{"error":{"message":"Incorrect API key provided: $key."}}""", json, key)
        assertEquals("Incorrect API key provided: ***.", echoed)
        val exception = AiClientException(AiError.Http(401, echoed))
        assertFalse(exception.message.orEmpty().contains(key))
        assertFalse(exception.toString().contains(key))
    }

    @Test
    fun `an address with a user name or a password is refused, and is never printed with them`() {
        for (url in listOf("https://user:secret@api.example/v1", "https://user@api.example/v1", "http://user:secret@192.168.1.10/v1")) {
            val refused = resolveAiEndpoint(url, "chat/completions", hasKey = false)
            assertEquals(url, AiEndpoint.Rejected(AiError.InvalidUrl), refused)
        }
        val printed = AiConnection(AiProviderPreset.CUSTOM, "https://user:secret@api.example/v1", "key").toString()
        assertFalse(printed, printed.contains("secret") || printed.contains("user"))
        assertTrue(printed, printed.contains("api.example"))
    }

    @Test
    fun `an address with a credential is caught also when it is no URL`() {
        assertTrue(hasAiUserInfo("user:secret@api.example/v1"))
        assertTrue(hasAiUserInfo("https://user:secret@api.example/v1"))
        assertFalse(hasAiUserInfo("https://api.example/v1/path@x"))
        assertFalse(hasAiUserInfo("http://192.168.1.10:11434/v1"))
        assertTrue("a slash in the password", hasAiUserInfo("https://user:pa/ss@api.example/v1"))
        assertTrue("a question mark in the password", hasAiUserInfo("https://user:pa?ss@api.example/v1"))
        assertEquals("(address hidden)", displayAiBaseUrl("https://user:pa/ss@api.example/v1"))
        assertEquals(AiEndpoint.Rejected(AiError.InvalidUrl), resolveAiEndpoint("user:secret@api.example/v1", "chat/completions", hasKey = false))
        val printed = AiConnection(AiProviderPreset.CUSTOM, "user:secret@api.example/v1", null).toString()
        assertFalse(printed, printed.contains("secret"))
    }

    private val searching = AiTextRequest("m", "hi", webSearch = true)

    private fun events(vararg data: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(data.joinToString("") { "event: x\ndata: $it\n\n" })

    @Test
    fun `a searching request goes to responses, counts its searches and keeps a remark off the first line`() = runBlocking {
        server.enqueue(
            events(
                """{"type":"response.created","response":{"error":null}}""",
                """{"type":"response.output_text.delta","delta":"Let me look."}""",
                """{"type":"response.output_text.done","text":"Let me look."}""",
                """{"type":"response.output_item.done","item":{"type":"web_search_call"}}""",
                """{"type":"response.output_item.done","item":{"type":"message"}}""",
                """{"type":"response.output_text.delta","delta":"one\ntw"}""",
                """{"type":"response.output_text.delta","delta":"o"}""",
                """{"type":"response.completed","response":{"output":"${"x".repeat(100_000)}"}}""",
            ),
        )
        var searches = 0
        val lines = client.streamText(connection(), searching) { if (isWebSearch(it)) searches++ }.toList()
        assertEquals(listOf("Let me look.", "one", "two"), lines)
        assertEquals(1, searches)
        assertEquals("/v1/responses", server.takeRequest().path)
    }

    @Test
    fun `a failed searching stream carries the provider's message`() = runBlocking {
        server.enqueue(events("""{"type":"response.failed","response":{"error":{"code":"x","message":"no quota"}}}"""))
        server.enqueue(events("""{"type":"error","code":"x","message":"overloaded"}"""))
        assertEquals(AiError.Http(200, "no quota"), streamError(connection(), searching))
        assertEquals(AiError.Http(200, "overloaded"), streamError(connection(), searching))
    }

    @Test
    fun `a custom server is never asked to search`() = runBlocking {
        server.enqueue(sse("one"))
        assertEquals(listOf("one"), client.streamText(connection(preset = AiProviderPreset.CUSTOM), searching).toList())
        assertEquals("/v1/chat/completions", server.takeRequest().path)
    }

    private class Toolbox(private val answer: (AiToolCall) -> String) : AiToolbox {
        val calls = java.util.Collections.synchronizedList(mutableListOf<AiToolCall>())
        override val tools = listOf(AiTool("look", "Looks.", JsonObject(emptyMap())))
        override suspend fun run(call: AiToolCall): String = answer(call).also { calls += call }
    }

    private fun callItem(id: String) =
        """{"type":"response.output_item.done","item":{"type":"function_call","call_id":"$id","name":"look","arguments":"{\"q\":1}"}}"""

    private val finished = """{"type":"response.completed","response":{}}"""

    private fun sentInput() = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

    @Test
    fun `a call is answered and sent back after everything the model gave out`() = runBlocking {
        val reasoning = """{"type":"reasoning","encrypted_content":"abc"}"""
        server.enqueue(events("""{"type":"response.output_item.done","item":$reasoning}""", callItem("c1"), callItem("c2"), finished))
        server.enqueue(events("""{"type":"response.output_text.delta","delta":"one\ntwo"}""", finished))
        val toolbox = Toolbox { "result of ${it.callId}" }

        val lines = client.streamWithTools({ connection() }, AiTextRequest("m", "hi"), toolbox).toList()

        assertEquals(listOf("one", "two"), lines)
        assertEquals(setOf("c1", "c2"), toolbox.calls.map { it.callId }.toSet())
        assertEquals("""{"q":1}""", toolbox.calls.first().arguments)
        assertEquals(1, sentInput().getValue("input").jsonArray.size)
        val second = sentInput().getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(json.parseToJsonElement(reasoning), second[1])
        assertEquals(listOf("function_call", "function_call"), second.subList(2, 4).map { it.getValue("type").jsonPrimitive.content })
        assertEquals(listOf("result of c1", "result of c2"), second.drop(4).map { it.getValue("output").jsonPrimitive.content })
        assertEquals(listOf("c1", "c2"), second.drop(4).map { it.getValue("call_id").jsonPrimitive.content })
    }

    @Test
    fun `a model that only calls is stopped after the last round, which may not call`() = runBlocking {
        repeat(6) { server.enqueue(events(callItem("c$it"), finished)) }
        val toolbox = Toolbox { "nothing" }

        assertEquals(emptyList<String>(), client.streamWithTools({ connection() }, AiTextRequest("m", "hi"), toolbox).toList())

        assertEquals(3, toolbox.calls.size)
        assertEquals(4, server.requestCount)
        val choices = List(4) { sentInput()["tool_choice"]?.jsonPrimitive?.content }
        assertEquals(listOf(null, null, null, "none"), choices)
    }

    @Test
    fun `nothing more is sent when the connection is gone, and searches are limited over all rounds`() = runBlocking {
        val search = """{"type":"response.output_item.done","item":{"type":"web_search_call"}}"""
        server.enqueue(events(search, search, search, callItem("c1"), finished))
        server.enqueue(events(callItem("c2"), finished))
        var asked = 0
        var searches = 0
        client.streamWithTools({ connection().takeIf { asked++ < 2 } }, searching, Toolbox { "x" }) { searches++ }.toList()

        assertEquals(3, searches)
        assertEquals(2, server.requestCount)
        val offered = List(2) { sentInput().getValue("tools").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content } }
        assertEquals(listOf(listOf("web_search", "function"), listOf("function")), offered)
    }
}
