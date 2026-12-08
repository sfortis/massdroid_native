package net.asksakis.massdroidv2.data.ai

import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

sealed interface AiConnectionTestResult {
    /** The model answered. [elapsedMs] is the time to its first line of text. */
    data class Passed(val elapsedMs: Long) : AiConnectionTestResult
    data class Failed(val error: AiError) : AiConnectionTestResult

    /** No model is chosen yet, so there is nothing to call. */
    data object NoModel : AiConnectionTestResult

    /** The provider accepted the request and sent no text within the time limit. */
    data object TimedOut : AiConnectionTestResult
}

/**
 * Checks a configuration with one small streamed request. It sends the chosen model and
 * reasoning effort, so a model that rejects the effort is reported here, by the provider's own
 * message, and not later in the middle of a mix.
 */
class AiConnectionTester @Inject constructor(
    private val client: OpenAiCompatClient,
) {
    suspend fun test(
        connection: AiConnection,
        modelId: String,
        effort: AiReasoningEffort,
        nowMs: () -> Long = System::currentTimeMillis,
    ): AiConnectionTestResult {
        if (modelId.isBlank()) return AiConnectionTestResult.NoModel
        val request = AiTextRequest(model = modelId, userPrompt = TEST_PROMPT, effort = effort)
        val startedAt = nowMs()
        return try {
            // The inner list tells an empty stream (one null) from a timeout (no list at all).
            val firstLine = withTimeoutOrNull(TIMEOUT_MS) { listOf(client.streamText(connection, request).firstOrNull()) }
            when {
                firstLine == null -> AiConnectionTestResult.TimedOut
                firstLine.single() == null -> AiConnectionTestResult.Failed(AiError.Malformed)
                else -> AiConnectionTestResult.Passed(nowMs() - startedAt)
            }
        } catch (e: AiClientException) {
            AiConnectionTestResult.Failed(e.error)
        }
    }

    private companion object {
        const val TEST_PROMPT = "Reply with the single word OK."

        /** A reasoning model may think for several seconds before its first word. */
        const val TIMEOUT_MS = 30_000L
    }
}
