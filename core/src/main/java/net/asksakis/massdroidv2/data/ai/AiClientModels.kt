package net.asksakis.massdroidv2.data.ai

import kotlinx.serialization.json.JsonObject
import java.io.IOException

/**
 * One entry of a provider's model list. OpenRouter fills [name], [supportedParameters] and
 * [outputModalities] (what the model gives out, such as "text" or "image"); OpenAI gives the id only.
 */
data class AiModel(
    val id: String,
    val name: String? = null,
    val supportedParameters: List<String>? = null,
    val outputModalities: List<String>? = null,
)

/**
 * Where and how to reach the provider. A plain class with its own [toString], so the API key
 * and a user name or password inside the address cannot reach a log line or an exception
 * message through string formatting.
 */
class AiConnection(
    val preset: AiProviderPreset,
    val baseUrl: String,
    val apiKey: String?,
) {
    override fun toString(): String = "AiConnection(preset=$preset, baseUrl=${displayAiBaseUrl(baseUrl)}, hasKey=${!apiKey.isNullOrBlank()})"
}

data class AiTextRequest(
    val model: String,
    val userPrompt: String,
    val systemPrompt: String? = null,
    val effort: AiReasoningEffort = AiReasoningEffort.PROVIDER_DEFAULT,
    /** Lets the model search the web. Ignored for a preset with no [AiProviderPreset.webSearchForm]. */
    val webSearch: Boolean = false,
    /** Functions the model may call, for a preset with a [AiProviderPreset.webSearchForm]. See [streamWithTools]. */
    val tools: List<AiTool> = emptyList(),
    /** False when the model has to answer now, without a further call or search. */
    val toolsAllowed: Boolean = true,
    /** What followed the user prompt so far: the model's own output items and the results of its calls. */
    val history: List<JsonObject> = emptyList(),
)

sealed interface AiError {
    /** The base URL is empty or cannot be parsed. */
    data object InvalidUrl : AiError

    /** Plain HTTP to a host that is not on a private network. No request was sent. */
    data object InsecureUrl : AiError

    /**
     * An API key is stored and the address is plain HTTP. No request was sent: a key is never
     * sent unencrypted, also not to a host on a private network.
     */
    data object KeyOverHttp : AiError

    /** The API key holds a character that an HTTP header cannot carry. No request was sent. */
    data object InvalidKey : AiError

    /** The provider answered with an error. [message] is its own text, for example an unsupported value. */
    data class Http(val status: Int, val message: String?) : AiError

    /** The request did not complete. [kind] is the exception class, never its message. */
    data class Network(val kind: String) : AiError

    /** The provider answered 200 with a body the client cannot read. */
    data object Malformed : AiError
}

sealed interface AiResult<out T> {
    data class Success<T>(val value: T) : AiResult<T>
    data class Failure(val error: AiError) : AiResult<Nothing>
}

/** How a streamed call fails. The message is the error's own description and holds no request data. */
class AiClientException(val error: AiError) : IOException(error.toString())

/**
 * Whether [key] can be sent as a bearer token: printable ASCII with no space. A key pasted with
 * a zero-width space or typed on a non-Latin keyboard fails this, and OkHttp would refuse to
 * build the header.
 */
fun isSendableApiKey(key: String): Boolean = key.isNotEmpty() && key.all { it.code in PRINTABLE_ASCII }

private val PRINTABLE_ASCII = 0x21..0x7E
