package net.asksakis.massdroidv2.data.ai

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiRequestBodyTest {

    private fun request(effort: AiReasoningEffort, system: String? = null) =
        AiTextRequest(model = "some-model", userPrompt = "pick tracks", systemPrompt = system, effort = effort)

    @Test
    fun `provider default sends no reasoning field in either form`() {
        for (form in AiReasoningForm.entries) {
            val body = buildChatRequestBody(request(AiReasoningEffort.PROVIDER_DEFAULT), form)
            assertFalse(body.containsKey("reasoning_effort"))
            assertFalse(body.containsKey("reasoning"))
        }
    }

    @Test
    fun `flat form writes reasoning_effort`() {
        val body = buildChatRequestBody(request(AiReasoningEffort.LOW), AiReasoningForm.FLAT)
        assertEquals("low", body.getValue("reasoning_effort").jsonPrimitive.content)
        assertFalse(body.containsKey("reasoning"))
    }

    @Test
    fun `nested form writes a reasoning object`() {
        val body = buildChatRequestBody(request(AiReasoningEffort.HIGH), AiReasoningForm.NESTED)
        assertEquals("high", body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        assertFalse(body.containsKey("reasoning_effort"))
    }

    @Test
    fun `body asks for a stream of the given model`() {
        val body = buildChatRequestBody(request(AiReasoningEffort.MEDIUM), AiReasoningForm.FLAT)
        assertEquals("some-model", body.getValue("model").jsonPrimitive.content)
        assertTrue(body.getValue("stream").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `system prompt comes first and is left out when blank`() {
        val with = buildChatRequestBody(request(AiReasoningEffort.LOW, system = "you are a DJ"), AiReasoningForm.FLAT)
        val roles = with.getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content }
        assertEquals(listOf("system", "user"), roles)

        val without = buildChatRequestBody(request(AiReasoningEffort.LOW, system = "  "), AiReasoningForm.FLAT)
        val messages = without.getValue("messages").jsonArray
        assertEquals(1, messages.size)
        assertEquals("pick tracks", messages[0].jsonObject.getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `presets pick the form their provider accepts`() {
        assertEquals(AiReasoningForm.FLAT, AiProviderPreset.OPENAI.reasoningForm)
        assertEquals(AiReasoningForm.NESTED, AiProviderPreset.OPENROUTER.reasoningForm)
        assertEquals(AiReasoningForm.FLAT, AiProviderPreset.CUSTOM.reasoningForm)
        assertEquals(AiReasoningEffort.PROVIDER_DEFAULT, AiProviderPreset.CUSTOM.defaultEffort)
        assertEquals(AiReasoningEffort.LOW, AiProviderPreset.OPENAI.defaultEffort)
        assertEquals(AiReasoningEffort.LOW, AiProviderPreset.OPENROUTER.defaultEffort)
        assertEquals(AiReasoningEffort.LOW, AiProviderPreset.OPENROUTER.recommendedEffort)
        assertEquals(null, AiProviderPreset.CUSTOM.recommendedEffort)
    }

    @Test
    fun `a search request names the tool as each provider writes it and is not stored`() {
        val openAi = buildSearchRequestBody(request(AiReasoningEffort.LOW, system = "you are a DJ"), AiWebSearchForm.OPENAI)
        assertEquals("you are a DJ", openAi.getValue("instructions").jsonPrimitive.content)
        assertEquals("pick tracks", openAi.getValue("input").jsonPrimitive.content)
        assertEquals("false", openAi.getValue("store").jsonPrimitive.content)
        assertEquals("low", openAi.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        val tool = openAi.getValue("tools").jsonArray.single().jsonObject
        assertEquals("web_search", tool.getValue("type").jsonPrimitive.content)
        assertEquals("low", tool.getValue("search_context_size").jsonPrimitive.content)

        val openRouter = buildSearchRequestBody(request(AiReasoningEffort.PROVIDER_DEFAULT), AiWebSearchForm.OPENROUTER)
        assertFalse(openRouter.containsKey("reasoning"))
        assertFalse(openRouter.containsKey("instructions"))
        val routed = openRouter.getValue("tools").jsonArray.single().jsonObject
        assertEquals("openrouter:web_search", routed.getValue("type").jsonPrimitive.content)
        assertEquals("low", routed.getValue("parameters").jsonObject.getValue("search_context_size").jsonPrimitive.content)
    }
}
