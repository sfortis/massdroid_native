package net.asksakis.massdroidv2.data.websocket

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "CommandResend"

/** How long a resend waits for the socket to come back before it is tried anyway. */
private const val RECONNECT_WAIT_MS = 2_000L

/** The pause before a resend, so a server that was busy is not asked again at once. */
private const val RESEND_DELAY_MS = 250L

/**
 * Sends [command] for an action the user is waiting on, up to [maxAttempts] times while it fails
 * with an error [retryOn] accepts. Any other error, and the last one, is thrown.
 *
 * [stillWanted] is asked just before each resend. When it says no, the command is dropped and the
 * result is false; true means that the command went out.
 */
internal suspend fun MaWebSocketClient.sendCommandWithRetry(
    command: String,
    args: MaCommandArgs,
    awaitResponse: Boolean = true,
    timeoutMs: Long = 30_000L,
    maxAttempts: Int = 2,
    stillWanted: () -> Boolean = { true },
    retryOn: (MaApiException) -> Boolean,
): Boolean {
    var attempt = 1
    while (true) {
        try {
            sendCommand(command, args, awaitResponse = awaitResponse, timeoutMs = timeoutMs)
            return true
        } catch (e: MaApiException) {
            if (attempt >= maxAttempts || !retryOn(e)) throw e
            Log.w(TAG, "'$command' failed on attempt $attempt (code=${e.code}), sending it again")
            if (e.isConnectionLost) {
                // The user is waiting on this command: do not leave the connection to an idle
                // retry that may be minutes away.
                reconnectNow("'$command' with the socket down")
                withTimeoutOrNull(RECONNECT_WAIT_MS) { connectionState.first { it is ConnectionState.Connected } }
            }
        }
        delay(RESEND_DELAY_MS)
        if (!stillWanted()) return false
        attempt++
    }
}
