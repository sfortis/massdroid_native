package net.asksakis.massdroidv2.data.ai

/**
 * Words in a model id that name a family which does not answer a chat request: embeddings,
 * speech, images, moderation and the legacy completion models. OpenAI's model list gives ids
 * only, so the id is all there is to go by.
 */
private val NON_CHAT_ID_WORDS = setOf(
    "embedding", "embeddings", "embed",
    "tts", "whisper", "transcribe", "audio", "realtime",
    "dall", "image", "sora",
    "moderation", "similarity",
    "instruct", "davinci", "babbage", "curie", "ada",
)

private val ID_WORD_SEPARATORS = Regex("[^a-z0-9]+")

/** Whether [id] names a model of a known non-chat family. An id that matches none is a chat model. */
internal fun isNonChatModelId(id: String): Boolean =
    id.lowercase().split(ID_WORD_SEPARATORS).any { it in NON_CHAT_ID_WORDS }

/**
 * The models of [preset] that the picker shows: the ones that can answer a chat request, with
 * the preset's recommended model first.
 *
 * The rule hides only what it knows to be something else, so a model the provider adds later
 * is shown. OpenRouter says what each model gives out, and a model that gives out no text is
 * hidden. A custom server lists only what it runs, so nothing is hidden there. A model that is
 * hidden wrongly can still be typed by its id.
 */
fun chatModels(preset: AiProviderPreset, models: List<AiModel>): List<AiModel> {
    val shown = when (preset) {
        AiProviderPreset.CUSTOM -> models
        AiProviderPreset.OPENAI, AiProviderPreset.OPENROUTER -> models.filter { model ->
            // An empty list says nothing about the model, like a missing one.
            model.outputModalities?.takeIf { it.isNotEmpty() }?.let { "text" in it } ?: !isNonChatModelId(model.id)
        }
    }
    val recommended = recommendedModelIn(preset, shown)
    return shown.sortedWith(compareByDescending<AiModel> { it.id == recommended }.thenBy { it.id.lowercase() })
}

/**
 * The id under which [models] lists the preset's recommended model, or null when the list does
 * not have it. OpenRouter prefixes ids with the vendor, as in `openai/<model>`.
 */
fun recommendedModelIn(preset: AiProviderPreset, models: List<AiModel>): String? {
    val wanted = preset.recommendedModelId ?: return null
    return models.firstOrNull { it.id == wanted }?.id ?: models.firstOrNull { it.id.endsWith("/$wanted") }?.id
}
