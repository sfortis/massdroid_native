package net.asksakis.massdroidv2.data.lyrics

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformLatest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LyricsProvider"
private const val LYRICS_REQUEST_TIMEOUT_MS = 6_000L
private const val SKIP_DEBOUNCE_MS = 300L
private const val MAX_ANSWERS = 24

@Singleton
class LyricsProvider @Inject constructor(
    private val wsClient: MaWebSocketClient
) {
    data class LrcLine(val timeMs: Long, val text: String)
    sealed interface LyricsContent {
        data class Plain(val text: String) : LyricsContent
        data class Synced(val rawLrc: String, val parsedLines: List<LrcLine>) : LyricsContent
    }

    /** Answers of this session by server and track, null for a track without lyrics. */
    private val answers = object : LinkedHashMap<String, LyricsContent?>(MAX_ANSWERS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsContent?>) = size > MAX_ANSWERS
    }

    /**
     * The lyrics of whatever [tracks] is playing, for the phone's and the TV's player. The
     * track's own lyrics are used when it carries them; otherwise Music Assistant is asked, once
     * the track has played for [SKIP_DEBOUNCE_MS], so skipping through a queue asks for nothing.
     * Each new value of [retries] asks again after a failure.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun follow(tracks: Flow<Track?>, retries: Flow<Int> = flowOf(0)): Flow<LyricsState> =
        combine(tracks.distinctUntilChanged { old, new -> old?.uri == new?.uri }, retries) { track, _ -> track }
            .transformLatest { track ->
                val known = track?.let(::withoutRequest)
                if (track == null || known != null) {
                    emit(known ?: LyricsState.Pending)
                    return@transformLatest
                }
                emit(LyricsState.Pending)
                delay(SKIP_DEBOUNCE_MS)
                emit(LyricsState.Loading)
                emit(fetch(track))
            }

    private fun withoutRequest(track: Track): LyricsState? {
        // An audiobook, a podcast episode or a radio station is not a song, so nothing is asked for it.
        if (track.mediaType != MediaType.TRACK) return LyricsState.Unavailable
        normalizeLyricsResult(track.lyrics, track.lrcLyrics)?.let { return LyricsState.Ready(it) }
        val key = answerKey(track)
        return synchronized(answers) { if (key in answers) stateOf(answers[key]) else null }
    }

    private suspend fun fetch(track: Track): LyricsState {
        val key = answerKey(track)
        val answer = try {
            requestLyrics(itemId = track.itemId, provider = track.provider)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Lyrics request failed: ${e.message}")
            return LyricsState.Failed
        }
        val texts = answer as? JsonArray ?: return LyricsState.Failed
        val content = normalizeLyricsResult(plain = texts.textAt(0), lrc = texts.textAt(1))
        synchronized(answers) { answers[key] = content }
        Log.d(TAG, "Lyrics for ${MediaIdentity.withoutAddressLogins(track.uri)}: ${content?.let { it::class.simpleName } ?: "none"}")
        return stateOf(content)
    }

    private fun stateOf(content: LyricsContent?): LyricsState =
        content?.let { LyricsState.Ready(it) } ?: LyricsState.Unavailable

    /** `library://track/5` is another song on another server. */
    private fun answerKey(track: Track): String = "${wsClient.serverInfo?.serverId}|${track.uri}"

    private fun JsonArray.textAt(index: Int): String? =
        (getOrNull(index) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private suspend fun requestLyrics(itemId: String, provider: String): JsonElement? {
        val trackJson = wsClient.sendCommand(
            MaCommands.Music.TRACKS_GET,
            buildJsonObject {
                put("item_id", itemId)
                put("provider_instance_id_or_domain", provider)
            },
            timeoutMs = LYRICS_REQUEST_TIMEOUT_MS
        ) ?: return null
        return wsClient.sendCommand(
            MaCommands.Metadata.GET_TRACK_LYRICS,
            buildJsonObject { put("track", trackJson) },
            timeoutMs = LYRICS_REQUEST_TIMEOUT_MS
        )
    }

    companion object {
        private val LRC_LINE_PATTERN = Regex("""\[\d+:\d+[.:]\d+]""")

        fun normalizeLyricsResult(plain: String?, lrc: String?): LyricsContent? {
            var normalizedPlain = plain?.takeIf { it.isNotBlank() }
            var normalizedLrc = lrc?.takeIf { it.isNotBlank() }

            if (normalizedLrc != null && !looksLikeLrc(normalizedLrc)) {
                if (normalizedPlain == null) normalizedPlain = normalizedLrc
                normalizedLrc = null
            } else if (normalizedLrc == null && normalizedPlain != null && looksLikeLrc(normalizedPlain)) {
                normalizedLrc = normalizedPlain
                normalizedPlain = null
            }

            return when {
                normalizedLrc != null -> {
                    val parsed = parseLrc(normalizedLrc)
                    if (parsed.isNotEmpty()) LyricsContent.Synced(normalizedLrc, parsed)
                    else normalizedPlain?.let { LyricsContent.Plain(it) }
                }
                normalizedPlain != null -> LyricsContent.Plain(normalizedPlain)
                else -> null
            }
        }

        fun looksLikeLrc(text: String): Boolean {
            val firstLines = text.lineSequence().take(5).toList()
            return firstLines.count { LRC_LINE_PATTERN.containsMatchIn(it) } >= 2
        }

        fun parseLrc(lrc: String): List<LrcLine> {
            val regex = Regex("""\[(\d+):(\d+)[.:](\d+)](.*)""")
            return lrc.lines().mapNotNull { line ->
                regex.find(line)?.let { match ->
                    val min = match.groupValues[1].toLong()
                    val sec = match.groupValues[2].toLong()
                    val ms = match.groupValues[3].padEnd(3, '0').take(3).toLong()
                    LrcLine((min * 60 + sec) * 1000 + ms, match.groupValues[4].trim())
                }
            }.sortedBy { it.timeMs }
        }
    }
}
