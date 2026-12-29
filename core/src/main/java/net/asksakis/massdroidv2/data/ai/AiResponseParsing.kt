package net.asksakis.massdroidv2.data.ai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_PROVIDER_MESSAGE_CHARS = 300
private const val SSE_DATA_PREFIX = "data:"
private const val SSE_DONE = "[DONE]"

/**
 * Reads a model list. OpenAI, OpenRouter and the local servers all answer `{"data": [{"id": ...}]}`;
 * OpenRouter adds `name` and `supported_parameters`. Entries without an id are skipped, and an id
 * that is listed twice is kept once. Returns null when the body is not a model list.
 */
internal fun parseModelList(body: String, json: Json): List<AiModel>? {
    val data = (parseObject(body, json)?.get("data") as? JsonArray) ?: return null
    return data.mapNotNull { element ->
        val entry = element as? JsonObject ?: return@mapNotNull null
        val id = entry.string("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        AiModel(
            id = id,
            name = entry.string("name")?.takeIf { it.isNotBlank() },
            supportedParameters = (entry["supported_parameters"] as? JsonArray)?.strings(),
            outputModalities = ((entry["architecture"] as? JsonObject)?.get("output_modalities") as? JsonArray)?.strings(),
        )
    }.distinctBy { it.id }
}

/**
 * The provider's own error text from an error body: `{"error": {"message": "..."}}`, or
 * `{"error": "..."}` on some local servers. [secret] is removed from it, because a provider may
 * quote the key it rejected.
 */
internal fun parseProviderMessage(body: String, json: Json, secret: String?): String? {
    val message = when (val error = parseObject(body, json)?.get("error")) {
        is JsonObject -> error.string("message")
        is JsonPrimitive -> error.takeIf { it.isString }?.content
        else -> null
    } ?: return null
    return providerText(message, secret)
}

/** A provider's error text, bounded and without the key. Null when it is blank. */
private fun providerText(message: String, secret: String?): String? {
    val text = message.trim().takeIf { it.isNotEmpty() } ?: return null
    val redacted = if (secret.isNullOrBlank()) text else text.replace(secret, "***")
    return redacted.take(MAX_PROVIDER_MESSAGE_CHARS)
}

internal sealed interface ChatStreamEvent {
    data class Delta(val text: String) : ChatStreamEvent
    data class Failed(val message: String?) : ChatStreamEvent
    data object Done : ChatStreamEvent

    /** One finished part of a Responses answer: a message, reasoning, a web search or a function call. */
    data class Item(val item: JsonObject) : ChatStreamEvent

    /** A comment, a keep-alive, a role-only chunk or anything else that carries no text. */
    data object Ignored : ChatStreamEvent
}

/** Reads one line of a Chat Completions event stream. */
internal fun parseChatStreamLine(line: String, json: Json, secret: String?): ChatStreamEvent {
    if (!line.startsWith(SSE_DATA_PREFIX)) return ChatStreamEvent.Ignored
    val payload = line.removePrefix(SSE_DATA_PREFIX).trim()
    if (payload == SSE_DONE) return ChatStreamEvent.Done
    val chunk = parseObject(payload, json) ?: return ChatStreamEvent.Ignored
    if (chunk["error"].let { it != null && it !is JsonNull }) return ChatStreamEvent.Failed(parseProviderMessage(payload, json, secret))
    val delta = ((chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject
    val text = delta?.string("content")
    return if (text.isNullOrEmpty()) ChatStreamEvent.Ignored else ChatStreamEvent.Delta(text)
}

/**
 * Reads one line of a Responses event stream. The end of a text part counts as a line break,
 * because a model may write a remark before it searches and start the answer in a new part.
 */
internal fun parseResponsesStreamLine(line: String, json: Json, secret: String?): ChatStreamEvent {
    if (!line.startsWith(SSE_DATA_PREFIX)) return ChatStreamEvent.Ignored
    val payload = line.removePrefix(SSE_DATA_PREFIX).trim()
    if (payload == SSE_DONE) return ChatStreamEvent.Done
    val event = parseObject(payload, json) ?: return ChatStreamEvent.Ignored
    return when (event.string("type")) {
        "response.output_text.delta" -> event.string("delta")?.takeIf { it.isNotEmpty() }
            ?.let { ChatStreamEvent.Delta(it) } ?: ChatStreamEvent.Ignored
        "response.output_text.done" -> ChatStreamEvent.Delta("\n")
        "response.output_item.done" -> (event["item"] as? JsonObject)?.let { ChatStreamEvent.Item(it) } ?: ChatStreamEvent.Ignored
        "response.completed", "response.incomplete" -> ChatStreamEvent.Done
        "response.failed" -> ChatStreamEvent.Failed(parseProviderMessage(event["response"].toString(), json, secret))
        "error" -> ChatStreamEvent.Failed(
            parseProviderMessage(payload, json, secret) ?: event.string("message")?.let { providerText(it, secret) },
        )
        else -> ChatStreamEvent.Ignored
    }
}

/**
 * Turns streamed text pieces into lines. A line is given out when its newline arrives, and
 * [finish] gives out the last line when the stream ends without one. Blank lines are dropped.
 * A line longer than [MAX_LINE_CHARS] is dropped whole, so an answer with no newlines cannot
 * grow without bound.
 */
internal class TextLineAssembler {
    private val pending = StringBuilder()
    private var dropping = false

    fun append(text: String): List<String> {
        pending.append(text)
        val lines = mutableListOf<String>()
        var newline = pending.indexOf("\n")
        while (newline >= 0) {
            // While dropping, this is the rest of the overlong line.
            if (!dropping) pending.substring(0, newline).trim().takeIf { it.isNotEmpty() }?.let(lines::add)
            dropping = false
            pending.delete(0, newline + 1)
            newline = pending.indexOf("\n")
        }
        if (pending.length > MAX_LINE_CHARS) {
            pending.setLength(0)
            dropping = true
        }
        return lines
    }

    fun finish(): String? {
        val last = pending.toString().trim()
        pending.setLength(0)
        val wasDropping = dropping
        dropping = false
        return last.takeIf { it.isNotEmpty() && !wasDropping }
    }

    companion object {
        const val MAX_LINE_CHARS = 4_000
    }
}

private fun parseObject(text: String, json: Json): JsonObject? = try {
    json.parseToJsonElement(text) as? JsonObject
} catch (_: SerializationException) {
    null
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content


private fun JsonArray.strings(): List<String> =
    mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
