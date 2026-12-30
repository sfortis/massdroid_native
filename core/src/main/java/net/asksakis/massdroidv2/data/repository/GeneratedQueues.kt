package net.asksakis.massdroidv2.data.repository

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import net.asksakis.massdroidv2.data.websocket.ServerQueue
import net.asksakis.massdroidv2.domain.model.PlayOrigin
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode

private const val TAG = "PlayerRepo"

/**
 * Which queues hold a list the app generated, and what the app put on every queue it filled. The
 * mode of a queue decides which artists are filtered out of it and why its plays are recorded.
 * Every id is the id of a queue; the repository resolves a grouped player to its group's queue.
 */
internal class GeneratedQueues {
    private val modes = ConcurrentHashMap<String, QueueFilterMode>()

    // The list the app sent to a generated queue, so a reconnect can tell whether the queue
    // still plays it (see recheck).
    private val content = ConcurrentHashMap<String, GeneratedQueueContent>()

    // Generated modes set aside at a disconnect, until the queue is seen again.
    private val awaitingRecheck = ConcurrentHashMap<String, QueueFilterMode>()

    /** The mode of a queue, or null when the app has not filled it in this connection. */
    fun modeOf(queueId: String): QueueFilterMode? = modes[queueId]

    /**
     * Why a play from [queueId] happened, derived from the queue's own filter mode.
     *
     * No new bookkeeping is needed for this: a generated queue already marks itself
     * as such so that blocked/suppressed filtering applies to it, and every manual
     * play path (library, artist, album, search, Android Auto) sets the mode back to
     * NORMAL. So the mode is exactly the question "did the engine put this here?".
     *
     * A mode we have never seen for this queue reads as UNKNOWN rather than ORGANIC:
     * claiming an unproven play as real taste is the mistake this column exists to
     * stop.
     */
    fun originOf(queueId: String): PlayOrigin = playOriginOf(modes[queueId])

    /** Whether the artists that Smart Listening suppressed are filtered out of a queue too. */
    fun filtersSuppressedArtists(queueId: String): Boolean = (modes[queueId] ?: QueueFilterMode.NORMAL) != QueueFilterMode.NORMAL

    /** Whatever the app put on this queue now, it is no longer a list it generated. */
    fun set(queueId: String, mode: QueueFilterMode) {
        modes[queueId] = mode
        content.remove(queueId)
    }

    /** Before a list is sent: returns the mode that [revert] puts back. */
    fun prepare(queueId: String, mode: QueueFilterMode, delivered: List<Track>, name: String?): QueueFilterMode? {
        if (delivered.isEmpty()) {
            content.remove(queueId)
        } else {
            content[queueId] = GeneratedQueueContent.of(delivered, name)
        }
        return modes.put(queueId, mode)
    }

    /**
     * The server took the list. Only what the queue reports from here on says whether it plays the
     * list: an update that arrived while the replace was on its way may still describe the old queue.
     */
    fun delivered(queueId: String) {
        content.computeIfPresent(queueId) { _, list -> list.with(GeneratedQueuePlayback.UNCONFIRMED) }
    }

    fun revert(queueId: String, previous: QueueFilterMode?) {
        content.remove(queueId)
        if (previous == null) modes.remove(queueId) else modes[queueId] = previous
    }

    /** The list that a queue in [mode] still plays, or null when it lost it. */
    fun playing(queueId: String, mode: QueueFilterMode): GeneratedQueueContent? =
        content[queueId]?.takeIf { modes[queueId] == mode && it.playback != GeneratedQueuePlayback.LOST }

    fun extend(queueId: String, tracks: List<Track>) {
        content.computeIfPresent(queueId) { _, list -> list.plus(tracks) }
    }

    /**
     * Follows, from the queue's own updates, whether a queue still plays the list the app
     * generated for it. Only [playing] reads the result. The mode and the list are not
     * changed here, so the filtering of a mix and its handling at a disconnect stay as they are.
     */
    fun observe(serverQueue: ServerQueue) {
        content.computeIfPresent(serverQueue.queueId) { _, list ->
            val item = serverQueue.currentItem?.mediaItem
            val held = item?.let { list.holds(it.uri, trackIdentityKey(it.artists?.firstOrNull()?.name, it.name)) }
            list.observed(hasItems = serverQueue.items > 0, currentItemHeld = held)
        }
    }

    /**
     * At a disconnect, sets aside the mode of every queue holding a list the app generated, and
     * forgets the others as before.
     *
     * The mode used to be forgotten for every queue, so after a network handover the rest of a
     * mix was recorded as UNKNOWN and its suppressed artists were no longer removed. Keeping it
     * outright is not safe either: while the app was away another client may have put the
     * listener's own music on the queue, and filtering that as a mix would remove tracks from
     * it. So the mode is held back, with no effect, until [recheck] sees the
     * queue again.
     */
    fun setAside() {
        moveGeneratedModesAside(modes, content.keys, awaitingRecheck)
    }

    /**
     * The first sight of a queue after a reconnect: its mode comes back only if the current
     * track is one the app sent, matched by uri or by recording, since the server may play
     * another version of a requested track. Anything else means the queue was replaced.
     */
    fun recheck(queueId: String, trackUri: String, leadArtist: String?, trackName: String?) {
        val mode = awaitingRecheck.remove(queueId) ?: return
        val list = content[queueId]
        if (list != null && list.holds(trackUri, trackIdentityKey(leadArtist, trackName))) {
            modes[queueId] = mode
            Log.d(TAG, "Reconnect: $queueId still plays its generated list, keeping $mode")
        } else {
            content.remove(queueId)
            Log.d(TAG, "Reconnect: $queueId no longer plays its generated list, dropping $mode")
        }
    }

    fun forget(queueId: String) {
        modes.remove(queueId)
        content.remove(queueId)
        awaitingRecheck.remove(queueId)
    }

    fun clear() {
        modes.clear()
        content.clear()
        awaitingRecheck.clear()
    }
}

/**
 * The tracks of a list the app generated for a queue, by uri and by recording identity
 * ([trackIdentityKey]), for telling after a reconnect whether the queue still plays that list.
 */
internal class GeneratedQueueContent(
    /** Insertion ordered, so [orderedUris] is the order the tracks were put on the queue. */
    private val uris: LinkedHashSet<String>,
    private val identityKeys: Set<String>,
    /** Whether the queue was seen playing this list. Read only by [GeneratedQueues.playing]. */
    val playback: GeneratedQueuePlayback = GeneratedQueuePlayback.UNCONFIRMED,
    /** The title of the list, when it has one (an AI mix). */
    val name: String? = null,
) {
    /** The tracks in the order they were put on the queue. */
    val orderedUris: List<String> get() = uris.toList()

    /** Whether the track with [uri] and [identityKey] is one of the list's tracks. */
    fun holds(uri: String, identityKey: String): Boolean =
        uri in uris || (identityKey.isNotBlank() && identityKey in identityKeys)

    /** The list with [tracks] added, for a list that grows while it plays. */
    fun plus(tracks: List<Track>): GeneratedQueueContent =
        of(tracks).let { added ->
            GeneratedQueueContent(LinkedHashSet(uris).apply { addAll(added.uris) }, identityKeys + added.identityKeys, playback, name)
        }

    fun with(playback: GeneratedQueuePlayback): GeneratedQueueContent =
        if (playback == this.playback) this else GeneratedQueueContent(uris, identityKeys, playback, name)

    /** The list after one update of its queue, see [nextGeneratedPlayback]. */
    fun observed(hasItems: Boolean, currentItemHeld: Boolean?): GeneratedQueueContent =
        with(nextGeneratedPlayback(playback, hasItems, currentItemHeld))

    companion object {
        fun of(tracks: List<Track>, name: String? = null) = GeneratedQueueContent(
            name = name,
            uris = tracks.mapNotNullTo(LinkedHashSet()) { it.uri.takeIf(String::isNotBlank) },
            identityKeys = tracks.mapNotNullTo(mutableSetOf()) { track ->
                // The lead artist as the queue reports it: the first credited one. Cutting the
                // joined names at a comma would split "Earth, Wind & Fire".
                trackIdentityKey(trackFirstArtistName(track), track.name).takeIf(String::isNotBlank)
            }
        )
    }
}

/** The origin recorded for a play on a queue with [mode]. A queue whose mode was never seen is not claimed as organic. */
internal fun playOriginOf(mode: QueueFilterMode?): PlayOrigin = when (mode) {
    QueueFilterMode.NORMAL -> PlayOrigin.ORGANIC
    QueueFilterMode.SMART_GENERATED -> PlayOrigin.SMART_MIX
    QueueFilterMode.RADIO_SMART -> PlayOrigin.GENRE_RADIO
    QueueFilterMode.AI_GENERATED -> PlayOrigin.AI_MIX
    null -> PlayOrigin.UNKNOWN
}

/**
 * What the updates of a queue have shown about the list the app generated for it.
 *
 * It answers one question, for a mix that is still being appended to: does the queue still play
 * the mix? The stored mode cannot answer it, because a queue can lose the mix without the app
 * doing anything: another client replaces it, it is cleared, or it is transferred to another
 * player and the source queue is left empty.
 */
internal enum class GeneratedQueuePlayback {
    /**
     * No update since the list was sent has shown one of its tracks as the current item. A
     * state that was not observed is not a negative, so the list still counts as playing.
     */
    UNCONFIRMED,

    /** An update showed a track of the list as the current item. */
    PLAYING,

    /** After [PLAYING], an update showed an empty queue or a current item that is not of the list. */
    LOST,
}

/**
 * The state after one queue update. [currentItemHeld] is null when the update names no current
 * item, and otherwise says whether the current item is a track of the list.
 *
 * - While [GeneratedQueuePlayback.UNCONFIRMED], another current item is not read as a loss. The
 *   first update after the replace is not proven to carry the new current item already. The
 *   cost: a queue replaced by another client before the first update of the app's own start is
 *   missed. And when the server plays versions whose uri and recording identity both differ
 *   from what was sent, the state never leaves UNCONFIRMED, and the check is the mode and the
 *   list alone.
 * - [GeneratedQueuePlayback.LOST] is final for a list. A listener who adds a track of their own
 *   to the mix therefore ends the appends when that track plays. That is acceptable while the
 *   appends last seconds. A continuation near the end of the queue (the planned next step of
 *   the AI mix) must revisit it, or one added track would cost the listener the continuation.
 */
internal fun nextGeneratedPlayback(
    current: GeneratedQueuePlayback,
    hasItems: Boolean,
    currentItemHeld: Boolean?,
): GeneratedQueuePlayback = when (current) {
    GeneratedQueuePlayback.LOST -> GeneratedQueuePlayback.LOST
    GeneratedQueuePlayback.UNCONFIRMED ->
        if (hasItems && currentItemHeld == true) GeneratedQueuePlayback.PLAYING else GeneratedQueuePlayback.UNCONFIRMED
    // An update that names no current item says nothing about what plays, so it changes nothing.
    GeneratedQueuePlayback.PLAYING ->
        if (!hasItems || currentItemHeld == false) GeneratedQueuePlayback.LOST else GeneratedQueuePlayback.PLAYING
}

/**
 * Moves the generated modes in [active] (those of queues in [generatedQueues]) into [awaiting]
 * and forgets every mode in [active].
 *
 * It runs on every Disconnected, Connecting and Error state, so a reconnect with retries runs it
 * several times in a row. [awaiting] is therefore added to and never cleared here: the first run
 * moves the modes, and a later run, which finds [active] already empty, must not wipe them. A
 * mode set during the reconnect is newer and replaces the one set aside for its queue.
 */
internal fun moveGeneratedModesAside(
    active: MutableMap<String, QueueFilterMode>,
    generatedQueues: Set<String>,
    awaiting: MutableMap<String, QueueFilterMode>,
) {
    for ((queueId, mode) in active) {
        if (mode != QueueFilterMode.NORMAL && queueId in generatedQueues) awaiting[queueId] = mode
    }
    active.clear()
}
