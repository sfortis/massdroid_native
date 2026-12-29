package net.asksakis.massdroidv2.data.ai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The body of a streamed Chat Completions call. The reasoning field is written in the form the
 * preset's provider accepts, and left out entirely for [AiReasoningEffort.PROVIDER_DEFAULT].
 */
internal fun buildChatRequestBody(request: AiTextRequest, form: AiReasoningForm): JsonObject = buildJsonObject {
    put("model", request.model)
    put("stream", true)
    putJsonArray("messages") {
        request.systemPrompt?.takeIf { it.isNotBlank() }?.let { system ->
            add(chatMessage("system", system))
        }
        add(chatMessage("user", request.userPrompt))
    }
    val effort = request.effort.wireValue ?: return@buildJsonObject
    when (form) {
        AiReasoningForm.FLAT -> put("reasoning_effort", effort)
        AiReasoningForm.NESTED -> putJsonObject("reasoning") { put("effort", effort) }
    }
}

/** At most this many searches for one answer: each costs money and time. */
internal const val MAX_SEARCHES = 3

/** The smallest amount of search results in the model's context. A set needs names, not articles. */
private const val SEARCH_CONTEXT_SIZE = "low"

/**
 * The body of a streamed Responses call, whose model may search the web or call functions. The
 * provider is asked not to store the answer, which it otherwise does for this API.
 */
internal fun buildResponsesRequestBody(request: AiTextRequest, form: AiWebSearchForm): JsonObject = buildJsonObject {
    put("model", request.model)
    put("stream", true)
    put("store", false)
    request.systemPrompt?.takeIf { it.isNotBlank() }?.let { put("instructions", it) }
    putJsonArray("input") {
        add(chatMessage("user", request.userPrompt))
        request.history.forEach { add(it) }
    }
    request.effort.wireValue?.let { effort -> putJsonObject("reasoning") { put("effort", effort) } }
    // It counts the provider's own tools only, not the functions.
    if (request.webSearch) put("max_tool_calls", MAX_SEARCHES)
    if (!request.toolsAllowed) put("tool_choice", "none")
    putJsonArray("tools") {
        if (request.webSearch) add(searchTool(form))
        request.tools.forEach { add(functionTool(it)) }
    }
}

private fun searchTool(form: AiWebSearchForm): JsonObject = buildJsonObject {
    when (form) {
        AiWebSearchForm.OPENAI -> {
            put("type", "web_search")
            put("search_context_size", SEARCH_CONTEXT_SIZE)
        }
        AiWebSearchForm.OPENROUTER -> {
            put("type", "openrouter:web_search")
            putJsonObject("parameters") { put("search_context_size", SEARCH_CONTEXT_SIZE) }
        }
    }
}

/** Not strict: strict mode wants every property required, and most arguments here are optional. */
private fun functionTool(tool: AiTool): JsonObject = buildJsonObject {
    put("type", "function")
    put("name", tool.name)
    put("description", tool.description)
    put("strict", false)
    put("parameters", tool.parameters)
}

private fun chatMessage(role: String, content: String): JsonObject = buildJsonObject {
    put("role", role)
    put("content", content)
}
