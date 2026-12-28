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

private fun chatMessage(role: String, content: String): JsonObject = buildJsonObject {
    put("role", role)
    put("content", content)
}
