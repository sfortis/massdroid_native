package net.asksakis.massdroidv2.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiModelFilterTest {

    private fun models(vararg ids: String) = ids.map { AiModel(it) }
    private val recommended = AiProviderPreset.OPENAI.recommendedModelId!!

    @Test
    fun `embedding models are hidden`() = assertNonChat("text-embedding-3-small", "text-embedding-ada-002", "nomic-embed-text")

    @Test
    fun `speech models are hidden`() =
        assertNonChat("tts-1", "tts-1-hd", "gpt-4o-mini-tts", "whisper-1", "gpt-4o-transcribe", "gpt-4o-audio-preview", "gpt-realtime")

    @Test
    fun `image and video models are hidden`() = assertNonChat("dall-e-3", "gpt-image-1", "sora-2")

    @Test
    fun `moderation models are hidden`() = assertNonChat("omni-moderation-latest", "text-moderation-stable")

    @Test
    fun `legacy completion models are hidden`() =
        assertNonChat("gpt-3.5-turbo-instruct", "davinci-002", "babbage-002", "text-curie-001", "text-ada-001", "text-similarity-ada-001")

    private fun assertNonChat(vararg ids: String) {
        for (id in ids) assertTrue(id, isNonChatModelId(id))
    }

    @Test
    fun `an id that matches no known family is shown, whatever its name`() {
        val chat = listOf(
            recommended, "gpt-4o", "gpt-4o-mini", "o3", "chatgpt-4o-latest", "gpt-5-codex", "some-future-model-9",
            // Words that only contain a family word must not match it.
            "adapter-xl", "imagine-chat", "audiobook-writer", "llama3", "granada-7",
        )
        for (id in chat) assertFalse(id, isNonChatModelId(id))
    }

    @Test
    fun `the OpenAI list keeps chat models, the recommended one first, then by id`() {
        val listed = models("gpt-4o", "whisper-1", "text-embedding-3-small", recommended, "dall-e-3", "Chat-b", "chat-a")
        assertEquals(listOf(recommended, "chat-a", "Chat-b", "gpt-4o"), chatModels(AiProviderPreset.OPENAI, listed).map { it.id })
    }

    @Test
    fun `OpenRouter goes by what a model gives out, and by the id only when the list does not say`() {
        val listed = listOf(
            AiModel("vendor/painter", outputModalities = listOf("image")),
            AiModel("vendor/embedding-named-chat", outputModalities = listOf("text")),
            AiModel("vendor/text-and-image", outputModalities = listOf("image", "text")),
            AiModel("vendor/plain-chat"),
            AiModel("vendor/whisper-large"),
        )
        assertEquals(
            listOf("vendor/embedding-named-chat", "vendor/plain-chat", "vendor/text-and-image"),
            chatModels(AiProviderPreset.OPENROUTER, listed).map { it.id },
        )
    }

    @Test
    fun `a custom server's list is not filtered`() {
        val listed = models("nomic-embed-text", "llama3", "whisper-large")
        assertEquals(listOf("llama3", "nomic-embed-text", "whisper-large"), chatModels(AiProviderPreset.CUSTOM, listed).map { it.id })
    }

    @Test
    fun `the recommended model is found by its id, or behind a vendor prefix`() {
        assertEquals(recommended, recommendedModelIn(AiProviderPreset.OPENAI, models("gpt-4o", recommended)))
        val prefixed = models("anthropic/other", "openai/$recommended", "openai/$recommended-mini")
        assertEquals("openai/$recommended", recommendedModelIn(AiProviderPreset.OPENROUTER, prefixed))
        assertEquals("openai/$recommended", chatModels(AiProviderPreset.OPENROUTER, prefixed).first().id)
    }

    @Test
    fun `a list without the recommended model has no mark, and a preset without one neither`() {
        assertNull(recommendedModelIn(AiProviderPreset.OPENAI, models("gpt-4o")))
        assertNull(recommendedModelIn(AiProviderPreset.CUSTOM, models(recommended)))
    }

    @Test
    fun `OpenAI and OpenRouter start with the recommended model`() {
        assertEquals(recommended, AiProviderPreset.OPENAI.defaultModelId)
        assertEquals("openai/$recommended", AiProviderPreset.OPENROUTER.defaultModelId)
        assertEquals("", AiProviderPreset.CUSTOM.defaultModelId)
    }

    @Test
    fun `an empty output list says nothing, so the id decides`() {
        val listed = listOf("vendor/chat", "vendor/whisper").map { AiModel(it, outputModalities = emptyList()) }
        assertEquals(listOf("vendor/chat"), chatModels(AiProviderPreset.OPENROUTER, listed).map { it.id })
    }
}
