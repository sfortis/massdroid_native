package net.asksakis.massdroidv2.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AiConnectionTesterTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val server = MockWebServer()
    private val tester = AiConnectionTester(OpenAiCompatClient(OkHttpClient(), json))

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.shutdown()

    /** No key: the mock server speaks plain HTTP, and a key is refused there. */
    private fun connection(key: String? = null) = AiConnection(AiProviderPreset.OPENAI, "http://127.0.0.1:${server.port}/v1", key)

    @Test
    fun `an answer passes and the request carries the chosen model and effort`() = runBlocking {
        server.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\ndata: [DONE]\n\n"))
        val result = tester.test(connection(), "the-model", AiReasoningEffort.LOW)
        assertTrue(result is AiConnectionTestResult.Passed)
        val body = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("the-model", body.getValue("model").jsonPrimitive.content)
        assertEquals("low", body.getValue("reasoning_effort").jsonPrimitive.content)
    }

    @Test
    fun `a rejected effort is reported with the provider's message`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Unsupported value: 'low'"}}"""))
        assertEquals(
            AiConnectionTestResult.Failed(AiError.Http(400, "Unsupported value: 'low'")),
            tester.test(connection(), "the-model", AiReasoningEffort.LOW),
        )
    }

    @Test
    fun `an answer with no text fails`() = runBlocking {
        server.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
        assertEquals(
            AiConnectionTestResult.Failed(AiError.Malformed),
            tester.test(connection(), "the-model", AiReasoningEffort.PROVIDER_DEFAULT),
        )
    }

    @Test
    fun `no model means no request`() = runBlocking {
        assertEquals(AiConnectionTestResult.NoModel, tester.test(connection(), "  ", AiReasoningEffort.LOW))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a key with a plain http address fails the test and sends nothing`() = runBlocking {
        assertEquals(
            AiConnectionTestResult.Failed(AiError.KeyOverHttp),
            tester.test(connection(key = "sk-test"), "the-model", AiReasoningEffort.LOW),
        )
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a key that cannot be sent fails the test and does not crash`() = runBlocking {
        val connection = AiConnection(AiProviderPreset.OPENAI, "https://api.example/v1", "sk-te\u200Bst")
        assertEquals(AiConnectionTestResult.Failed(AiError.InvalidKey), tester.test(connection, "the-model", AiReasoningEffort.LOW))
    }
}
