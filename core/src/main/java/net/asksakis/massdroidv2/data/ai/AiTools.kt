package net.asksakis.massdroidv2.data.ai

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A function the model may call. [parameters] is the JSON schema of its arguments. */
class AiTool(val name: String, val description: String, val parameters: JsonObject)

/** One call the model asks for. [arguments] is the JSON text the model wrote, which may be malformed. */
data class AiToolCall(val callId: String, val name: String, val arguments: String)

/** The functions of one conversation. */
interface AiToolbox {
    val tools: List<AiTool>

    /** The answer the model reads. A call that cannot be served is answered with a text that says so, not an exception. */
    suspend fun run(call: AiToolCall): String
}

/** The model may ask for functions this many times, and has to answer after that. */
private const val MAX_TOOL_ROUNDS = 3

/** The calls served in one round. The others are answered with a refusal, because every call needs an answer. */
private const val MAX_CALLS_PER_ROUND = 6

private const val TOO_MANY_CALLS = "Not run: too many calls at once."

/** What OpenRouter puts before the type of its own server tools. */
private const val SERVER_TOOL_PREFIX = "openrouter:"

/**
 * [OpenAiCompatClient.streamText] for a model that may call the functions of [toolbox]. When a
 * response ends with calls, they are run and the conversation is sent again with everything the
 * model gave out, its reasoning included, and the results. The provider stores nothing, so the
 * whole conversation travels each time. The lines of every response are given out as they arrive.
 *
 * [connection] is asked before each request, and the conversation ends when it gives null, so
 * nothing is sent to a provider the user has left meanwhile. Whether the model may search is
 * decided once, by [request], for the whole conversation. Use it only with a preset that has a [AiProviderPreset.webSearchForm]; [onSearch] is called
 * after each web search. The limit of searches holds for the whole conversation.
 */
fun OpenAiCompatClient.streamWithTools(
    connection: suspend () -> AiConnection?,
    request: AiTextRequest,
    toolbox: AiToolbox,
    onSearch: () -> Unit = {},
): Flow<String> = flow {
    val history = mutableListOf<JsonObject>()
    var searches = 0
    for (round in 0..MAX_TOOL_ROUNDS) {
        val items = mutableListOf<JsonObject>()
        val turn = request.copy(
            tools = toolbox.tools,
            toolsAllowed = round < MAX_TOOL_ROUNDS,
            history = history.toList(),
            webSearch = request.webSearch && searches < MAX_SEARCHES,
        )
        emitAll(
            streamText(connection() ?: return@flow, turn) { item ->
                items += item
                if (isWebSearch(item)) {
                    searches++
                    onSearch()
                }
            },
        )
        val calls = items.mapNotNull(::toolCallOf)
        if (calls.isEmpty() || !turn.toolsAllowed) return@flow
        // OpenRouter runs its server tools itself, and their items are not part of the input it documents.
        history += items.filterNot { it.text("type").orEmpty().startsWith(SERVER_TOOL_PREFIX) }
        history += coroutineScope {
            calls.mapIndexed { index, call ->
                async { toolResult(call, if (index < MAX_CALLS_PER_ROUND) toolbox.run(call) else TOO_MANY_CALLS) }
            }.awaitAll()
        }
    }
}

internal fun isWebSearch(item: JsonObject): Boolean = item.text("type").orEmpty().contains("web_search")

private fun toolCallOf(item: JsonObject): AiToolCall? {
    if (item.text("type") != "function_call") return null
    val callId = item.text("call_id") ?: return null
    return AiToolCall(callId, item.text("name").orEmpty(), item.text("arguments").orEmpty())
}

private fun toolResult(call: AiToolCall, output: String): JsonObject = buildJsonObject {
    put("type", "function_call_output")
    put("call_id", call.callId)
    put("output", output)
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
