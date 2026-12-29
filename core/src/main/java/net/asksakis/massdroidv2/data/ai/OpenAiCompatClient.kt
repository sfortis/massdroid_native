package net.asksakis.massdroidv2.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * A client for OpenAI-compatible servers: the model list and one streamed Chat Completions call.
 * Chat Completions is the one shape OpenAI, OpenRouter and the local servers (Ollama, LM Studio)
 * all speak. A request that may search the web or call functions goes to the Responses API
 * instead, which OpenAI and OpenRouter offer.
 *
 * The HTTP client is derived from the app's plain OkHttp client, not from the Music Assistant
 * one, so it carries no client certificate and verifies host names as usual. It follows no
 * redirects, because a redirect could move a request with the key off HTTPS or to another host.
 * The API key is sent over HTTPS only (see [resolveAiEndpoint]). Everything read from the server
 * is bounded in size. Nothing here writes to the log: the request carries the API key and the
 * user's listening data.
 */
@Singleton
class OpenAiCompatClient @Inject constructor(
    baseClient: OkHttpClient,
    private val json: Json,
) {
    private val client: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val streamClient: OkHttpClient = client.newBuilder()
        .callTimeout(STREAM_CALL_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    /** The provider's models, in the provider's order. Cancelling the caller cancels the HTTP call. */
    suspend fun listModels(connection: AiConnection): AiResult<List<AiModel>> {
        val request = try {
            request(connection, PATH_MODELS).get().build()
        } catch (e: AiClientException) {
            return AiResult.Failure(e.error)
        }
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resume(AiResult.Failure(AiError.Network(e.javaClass.simpleName)))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use { readModelList(it, connection) }
                        } catch (e: IOException) {
                            AiResult.Failure(AiError.Network(e.javaClass.simpleName))
                        }
                        continuation.resume(result)
                    }
                },
            )
        }
    }

    private fun readModelList(response: Response, connection: AiConnection): AiResult<List<AiModel>> {
        if (!response.isSuccessful) return AiResult.Failure(httpError(response, connection))
        val body = readBounded(response, MAX_MODEL_LIST_BYTES)
        val models = body.text.takeIf { body.complete }?.let { parseModelList(it, json) }
        return models?.let { AiResult.Success(it) } ?: AiResult.Failure(AiError.Malformed)
    }

    /**
     * Sends [request] and gives out the answer's text one line at a time, each as soon as its
     * newline arrives; the last line is given out at the end of the stream even without one.
     * Blank lines are dropped. The flow is cold, fails with [AiClientException], and cancelling
     * its collector cancels the HTTP call. [onItem] is called, on another thread, with each
     * finished part of a Responses answer, all before the flow ends.
     */
    fun streamText(connection: AiConnection, request: AiTextRequest, onItem: (JsonObject) -> Unit = {}): Flow<String> = callbackFlow {
        val responsesForm = connection.preset.webSearchForm?.takeIf { request.webSearch || request.tools.isNotEmpty() }
        val body = when (responsesForm) {
            null -> buildChatRequestBody(request, connection.preset.reasoningForm)
            else -> buildResponsesRequestBody(request, responsesForm)
        }.toString()
        val format = if (responsesForm == null) StreamFormat.CHAT else StreamFormat.RESPONSES
        val call = streamClient.newCall(
            request(connection, format.path)
                .header("Accept", "text/event-stream")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        )
        // Set only when the collector cancels. call.isCanceled() is no substitute: OkHttp's call
        // timeout cancels the call too, and a stream cut by it must stay a network error.
        val cancelledByCollector = AtomicBoolean(false)
        launch(Dispatchers.IO) {
            try {
                readStream(call, connection, format, onItem) { line -> send(line) }
                close()
            } catch (e: AiClientException) {
                close(e)
            } catch (e: IOException) {
                // A call the collector cancelled fails with a closed socket. That is the cancel,
                // not a network error, and reporting it as one could fail the collector instead
                // of cancelling it.
                if (cancelledByCollector.get()) close() else close(AiClientException(AiError.Network(e.javaClass.simpleName)))
            }
        }
        awaitClose {
            cancelledByCollector.set(true)
            call.cancel()
        }
    }

    /** The two stream formats: where the call goes, how a line is read and how long one may be. */
    private enum class StreamFormat(
        val path: String,
        val maxLineBytes: Long,
        val parse: (line: String, json: Json, secret: String?) -> ChatStreamEvent,
    ) {
        CHAT("chat/completions", 64L * 1024, ::parseChatStreamLine),

        /** The last event repeats the whole answer with its search results, so a line may be longer. */
        RESPONSES("responses", 1024L * 1024, ::parseResponsesStreamLine),
    }

    private suspend fun readStream(
        call: Call,
        connection: AiConnection,
        format: StreamFormat,
        onItem: (JsonObject) -> Unit,
        emit: suspend (String) -> Unit,
    ) {
        call.execute().use { response ->
            if (!response.isSuccessful) throw AiClientException(httpError(response, connection))
            val source = response.body?.source() ?: throw AiClientException(AiError.Malformed)
            val lines = TextLineAssembler()
            // A provider can answer 200 with a plain JSON error and no event stream at all.
            val notEvents = StringBuilder()
            var sawEvent = false
            var charsRead = 0L
            while (true) {
                val sseLine = readLineBounded(source, format.maxLineBytes) ?: break
                charsRead += sseLine.length
                if (charsRead > MAX_STREAM_CHARS) throw AiClientException(AiError.Malformed)
                if (sseLine.startsWith(SSE_DATA_PREFIX)) sawEvent = true
                when (val event = format.parse(sseLine, json, connection.apiKey)) {
                    is ChatStreamEvent.Delta -> lines.append(event.text).forEach { emit(it) }
                    is ChatStreamEvent.Failed -> throw AiClientException(AiError.Http(response.code, event.message))
                    is ChatStreamEvent.Item -> onItem(event.item)
                    ChatStreamEvent.Done -> break
                    ChatStreamEvent.Ignored ->
                        if (!sawEvent && notEvents.length < MAX_ERROR_BYTES) notEvents.append(sseLine).append('\n')
                }
            }
            if (!sawEvent && notEvents.isNotBlank()) {
                val message = parseProviderMessage(notEvents.toString(), json, connection.apiKey)
                throw AiClientException(message?.let { AiError.Http(response.code, it) } ?: AiError.Malformed)
            }
            lines.finish()?.let { emit(it) }
        }
    }

    /** The next line, or null at the end. A line longer than [maxBytes] fails the stream. */
    private fun readLineBounded(source: BufferedSource, maxBytes: Long): String? {
        val newline = source.indexOf('\n'.code.toByte(), 0, maxBytes)
        if (newline == -1L && source.request(maxBytes)) throw AiClientException(AiError.Malformed)
        return source.readUtf8Line()
    }

    /** The request for [path], or [AiClientException] when the connection may not be used as it is. */
    private fun request(connection: AiConnection, path: String): Request.Builder {
        val key = connection.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val url = when (val endpoint = resolveAiEndpoint(connection.baseUrl, path, hasKey = key != null)) {
            is AiEndpoint.Ok -> endpoint.url
            is AiEndpoint.Rejected -> throw AiClientException(endpoint.error)
        }
        if (key != null && !isSendableApiKey(key)) throw AiClientException(AiError.InvalidKey)
        return aiRequest(url, key)
    }

    private fun httpError(response: Response, connection: AiConnection): AiError.Http =
        AiError.Http(response.code, parseProviderMessage(readBounded(response, MAX_ERROR_BYTES).text, json, connection.apiKey))

    private companion object {
        const val PATH_MODELS = "models"
        const val CONNECT_TIMEOUT_S = 15L

        /**
         * The longest silence allowed inside one response. A reasoning model sends nothing while
         * it thinks, which took about 10 s at the default effort in the 2026-12-07 measurement.
         */
        const val READ_TIMEOUT_S = 120L

        /** The longest a streamed call may take in all. A mix of 20 tracks took 11 to 25 s in the same measurement. */
        const val STREAM_CALL_TIMEOUT_S = 180L

        /** OpenRouter lists a few hundred models in about 400 kB. */
        const val MAX_MODEL_LIST_BYTES = 2L * 1024 * 1024
        const val MAX_ERROR_BYTES = 16L * 1024

        /**
         * The most one streamed answer may hold in all. Each token arrives in an event of a few
         * hundred characters, so this leaves room for tens of thousands of tokens.
         */
        const val MAX_STREAM_CHARS = 16L * 1024 * 1024
        const val SSE_DATA_PREFIX = "data:"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * The request for [url]. The bearer header is built for HTTPS only; [resolveAiEndpoint] already
 * refuses a key with plain HTTP, and this is the second place that keeps a key off it.
 */
internal fun aiRequest(url: HttpUrl, key: String?): Request.Builder {
    val builder = Request.Builder().url(url)
    if (key != null && url.isHttps) builder.header("Authorization", "Bearer $key")
    return builder
}

internal class BoundedBody(val text: String, val complete: Boolean)

/** At most [maxBytes] of the body. [BoundedBody.complete] is false when the body is longer. */
internal fun readBounded(response: Response, maxBytes: Long): BoundedBody {
    val source = response.body?.source() ?: return BoundedBody("", complete = true)
    val complete = !source.request(maxBytes + 1)
    return BoundedBody(source.buffer.readUtf8(minOf(source.buffer.size, maxBytes)), complete)
}
