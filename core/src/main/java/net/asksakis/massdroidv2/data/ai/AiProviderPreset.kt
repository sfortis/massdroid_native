package net.asksakis.massdroidv2.data.ai

/** How a provider wants the reasoning effort written in a Chat Completions request. */
enum class AiReasoningForm {
    /** `"reasoning_effort": "low"`, the OpenAI form, which most compatible servers copy. */
    FLAT,

    /** `"reasoning": {"effort": "low"}`, the OpenRouter form. */
    NESTED,
}

/**
 * How a provider writes its web search tool in a Responses request (read from both providers'
 * documentation on 2026-12-29). Chat Completions offers it for special search models only at
 * OpenAI, so a call that may search goes to `/responses`.
 */
enum class AiWebSearchForm {
    /** `{"type": "web_search", "search_context_size": "low"}` */
    OPENAI,

    /** `{"type": "openrouter:web_search", "parameters": {"search_context_size": "low"}}` */
    OPENROUTER,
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
    /** The effort a new section starts with. The picker marks it as recommended where a model is recommended too. */
    val defaultEffort: AiReasoningEffort,
    /** The model the picker marks as recommended, by its bare name. Null when there is none. */
    val recommendedModelId: String? = null,
    /** The model id of a section in which the user chose none, as this provider writes it, or the empty string. */
    val defaultModelId: String = "",
    /** Null when the provider is not known to offer the Responses API, which web search and function calls need. */
    val webSearchForm: AiWebSearchForm? = null,
) {
    OPENAI(
        "openai",
        "https://api.openai.com/v1",
        AiReasoningForm.FLAT,
        AiReasoningEffort.LOW,
        RECOMMENDED_MODEL,
        RECOMMENDED_MODEL,
        AiWebSearchForm.OPENAI,
    ),

    /** The id carries the vendor's prefix here, as OpenRouter's public model list writes it (read 2026-12-28). */
    OPENROUTER(
        "openrouter",
        "https://openrouter.ai/api/v1",
        AiReasoningForm.NESTED,
        AiReasoningEffort.LOW,
        RECOMMENDED_MODEL,
        "openai/$RECOMMENDED_MODEL",
        AiWebSearchForm.OPENROUTER,
    ),

    /** Any OpenAI-compatible server. Many local models reject a reasoning field, so none is sent by default. */
    CUSTOM("custom", null, AiReasoningForm.FLAT, AiReasoningEffort.PROVIDER_DEFAULT);

    /** Whether a described mix can look into the listener's own music: the lookups are function calls of the Responses API. */
    val looksUpLibrary: Boolean get() = webSearchForm != null

    /** The effort the picker marks as recommended. Null for [CUSTOM], where nothing is known about the model. */
    val recommendedEffort: AiReasoningEffort? get() = defaultEffort.takeIf { recommendedModelId != null }

    companion object {
        fun fromStored(id: String?): AiProviderPreset = entries.firstOrNull { it.storedId == id } ?: OPENAI
    }
}

/**
 * The model the AI Smart Mix was tried with and liked by the owner (2026-12-07). A model id goes
 * stale; this is the one place to change it.
 */
private const val RECOMMENDED_MODEL = "gpt-6.2-astra"
