package net.asksakis.massdroidv2.data.ai

/** How a provider wants the reasoning effort written in a Chat Completions request. */
enum class AiReasoningForm {
    /** `"reasoning_effort": "low"`, the OpenAI form, which most compatible servers copy. */
    FLAT,

    /** `"reasoning": {"effort": "low"}`, the OpenRouter form. */
    NESTED,
}

/**
 * The reasoning effort the user picked. [wireValue] is null for [PROVIDER_DEFAULT], which sends
 * no reasoning field at all, so it works with models that reject the field.
 */
enum class AiReasoningEffort(val storedId: String, val wireValue: String?) {
    PROVIDER_DEFAULT("default", null),
    LOW("low", "low"),
    MEDIUM("medium", "medium"),
    HIGH("high", "high");

    companion object {
        fun fromStored(id: String?): AiReasoningEffort? = entries.firstOrNull { it.storedId == id }
    }
}

/**
 * A provider the AI Smart Mix section offers. The base URL includes the version segment, as the
 * OpenAI SDKs write it, and the client appends `/models` and `/chat/completions`.
 */
enum class AiProviderPreset(
    val storedId: String,
    /** Null for [CUSTOM], where the user types the address. */
    val defaultBaseUrl: String?,
    val reasoningForm: AiReasoningForm,
    /** The effort a new section starts with, which the picker marks as recommended. */
    val defaultEffort: AiReasoningEffort,
    /** The model the picker marks as recommended, by its bare name. Null when there is none. */
    val recommendedModelId: String? = null,
    /**
     * Whether [recommendedModelId] is the model of a section in which none was chosen yet. Only
     * where the id is known to be exactly this on the provider.
     */
    val startsWithRecommended: Boolean = false,
) {
    OPENAI("openai", "https://api.openai.com/v1", AiReasoningForm.FLAT, AiReasoningEffort.LOW, RECOMMENDED_MODEL, true),

    /** The id carries a vendor prefix here that was not verified, so the model is marked in the list and not preselected. */
    OPENROUTER("openrouter", "https://openrouter.ai/api/v1", AiReasoningForm.NESTED, AiReasoningEffort.LOW, RECOMMENDED_MODEL),

    /** Any OpenAI-compatible server. Many local models reject a reasoning field, so none is sent by default. */
    CUSTOM("custom", null, AiReasoningForm.FLAT, AiReasoningEffort.PROVIDER_DEFAULT);

    /** The model id of a section in which the user chose none, or the empty string. */
    val defaultModelId: String get() = recommendedModelId?.takeIf { startsWithRecommended }.orEmpty()

    companion object {
        fun fromStored(id: String?): AiProviderPreset = entries.firstOrNull { it.storedId == id } ?: OPENAI
    }
}

/**
 * The model the AI Smart Mix was tried with and liked by the owner (2026-12-07). A model id goes
 * stale; this is the one place to change it.
 */
private const val RECOMMENDED_MODEL = "gpt-6.2-astra"
