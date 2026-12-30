package net.asksakis.massdroidv2.domain.repository

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import net.asksakis.massdroidv2.domain.model.GroupProviderOption
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.PlayerConfig
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.QueueItemsSnapshot
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.model.Track

data class PlayerDiscontinuityCommand(
    val playerId: String,
    val kind: Kind
) {
    enum class Kind {
        NEXT,
        PREVIOUS,
        SEEK
    }
}

data class PlaybackPosition(
    val queueId: String?,
    val queueItemId: String?,
    val trackUri: String?,
    val position: Double
)

/** Where a queue plays now, with the length of its current track (0 when it has none), in seconds. */
data class QueuePosition(
    val position: Double,
    val duration: Double
)

data class PlayerSelectionLock(
    val playerId: String,
    val reason: String
)

interface PlayerRepository {
    val players: StateFlow<List<Player>>
    val selectedPlayer: StateFlow<Player?>

    /**
     * The player the user chose that is offline or not listed yet, selected again when it is
     * back. Null when none is awaited. [selectedPlayer] is null while a chosen player is offline.
     */
    val awaitedPlayerId: StateFlow<String?>
    val selectionLock: StateFlow<PlayerSelectionLock?>
    val queueState: StateFlow<QueueState?>
    val elapsedTime: StateFlow<Double>
    val playbackPosition: StateFlow<PlaybackPosition?>

    /**
     * Emits the same PlaybackPosition that lands in [playbackPosition], but only
     * for **server-confirmed** events (QUEUE_TIME_UPDATED) — not for the local
     * 500ms interpolation ticker. Subscribers that need to know "the server just
     * told us the true position" (e.g. AndroidAutoController, to push an
     * invalidate to the AA host) should observe this flow instead of polling
     * the StateFlow.
     */
    val serverPositionUpdates: SharedFlow<PlaybackPosition>

    /** Emits immediately when a playback command is issued, before server round-trip. */
    val playbackIntent: SharedFlow<PlaybackIntent>

    /** Emits when an action requires a selected player but none is available. */
    val noPlayerSelectedEvent: SharedFlow<Unit>

    /**
     * Emits when a play/next command is rejected because the queue has no more
     * tracks (MA error code 11). The server keeps the last track as current_media
     * for display, so the UI shows a track + play button that silently fails;
     * this lets the UI surface a "nothing left to play" notice instead.
     */
    val queueEndedEvent: SharedFlow<Unit>

    /** Emits the queue ID whenever QUEUE_ITEMS_UPDATED or QUEUE_UPDATED fires for the selected player. */
    val queueItemsChanged: SharedFlow<String>

    /**
     * Canonical snapshot of the items in the selected queue. Updated
     * by a single debounced fetcher inside the data layer so multiple
     * consumers (AA, NowPlaying, Queue screen, blocked-artist cleanup)
     * share one `player_queues/items` RPC per queue change instead of
     * each issuing their own. `null` means we have not fetched yet for
     * the current queue (or the queue cleared); subscribers should
     * render a loading/empty state.
     */
    val queueItems: StateFlow<QueueItemsSnapshot?>

    /**
     * Force an immediate refresh of [queueItems] for [queueId],
     * bypassing the debounce. Used by error-recovery paths in the UI
     * (e.g. a failed queue move that needs an authoritative re-sync).
     * Concurrent callers share the in-flight RPC.
     */
    suspend fun refreshQueueItems(queueId: String)

    /**
     * Pull the authoritative active-queue state (current item + position) for the
     * selected player from the server. Used so a surface like the full player can
     * fetch fresh state on open instead of waiting for the next (sparse) push
     * event. No-op when no player is selected.
     */
    suspend fun refreshActiveQueue()

    /**
     * Asks the server where the queue of [playerId] plays now, whether or not that player is
     * selected. [Player.currentMedia] cannot answer this: its elapsed time is written at a seek
     * or a track change and stays the same while the track plays. Null when the server does
     * not answer or the player has no queue.
     */
    suspend fun fetchQueuePosition(playerId: String): QueuePosition?

    /** Emits explicit discontinuities like next/previous/seek so buffered local playback can reset policy. */
    val discontinuityCommands: SharedFlow<PlayerDiscontinuityCommand>

    /**
     * Announce a transport discontinuity for a command this repository did not send.
     * A queue jump (play_index) moves the timeline exactly as next/previous does, but
     * it is a queue command and goes out through [MusicRepository], so the caller that
     * orchestrates the two announces it here. Local buffered playback needs this to
     * drop what it has already decoded ahead.
     */
    fun signalDiscontinuity(playerId: String, kind: PlayerDiscontinuityCommand.Kind)

    /**
     * Transient on-screen volume display. The phone's system volume bar covers
     * STREAM_MUSIC adjustments for local playback, but remote MA players have
     * no system surface — when the user adjusts their volume via hardware keys
     * or AA controls, the app shows its own overlay populated from this flow.
     * The repository auto-clears the value ~2.5 s after the latest update so
     * the overlay fades out by itself.
     */
    val volumeOsd: StateFlow<VolumeOsdState?>

    /** Show or refresh the volume overlay. Resets the auto-hide timer. */
    fun showVolumeOsd(playerName: String, volume: Int, isGroup: Boolean = false, isMuted: Boolean = false)

    data class VolumeOsdState(
        val playerName: String,
        val volume: Int,
        val isGroup: Boolean,
        val isMuted: Boolean,
        /**
         * Monotonically increasing token. The UI reads this to retrigger the
         * fade-in animation when rapid key presses arrive (otherwise
         * AnimatedVisibility would stay visible without a new "enter" cue).
         */
        val token: Long,
    )

    /** A list the app generated for a queue: its [name], when it has one, and its tracks in queue order. */
    data class GeneratedQueue(val name: String?, val trackUris: List<String>)

    enum class QueueFilterMode {
        NORMAL,
        SMART_GENERATED,
        RADIO_SMART,

        /** A list the AI Smart Mix engine chose. It is filtered like [SMART_GENERATED] and recorded under its own origin. */
        AI_GENERATED
    }

    fun requireSelectedPlayerId(): String?
    suspend fun refreshPlayers()
    /**
     * Select [playerId], unless a [PlayerSelectionLock] pins the selection
     * elsewhere.
     *
     * @return true when the selection is in effect, false when a lock rejected
     * it. Automatic callers need the answer: a room confirmed while the car-audio
     * lock was held used to be dropped here while the caller logged success, and
     * because the room detector does not confirm the same room twice the switch
     * was lost for good.
     */
    fun selectPlayer(playerId: String): Boolean
    fun setSelectionLock(lock: PlayerSelectionLock?)

    suspend fun play(playerId: String)
    suspend fun pause(playerId: String, cause: PlaybackIntentCause = PlaybackIntentCause.LISTENER)

    /**
     * Pause and suspend until the server answers the command, or until the wait
     * ends without one.
     *
     * [pause] is fire-and-forget, which is the right shape for a UI tap: the
     * server's own state event updates the UI, and a dead socket costs nothing
     * because the user is looking at the screen and can tap again. Use this
     * variant when a later step has to happen after the pause rather than
     * alongside it.
     *
     * It does NOT prove delivery. A connection lost mid-wait resolves the pending
     * request as "no answer" rather than an error, so this returns normally and
     * the caller cannot tell that apart from a server that answered nothing.
     * Ordering is what it buys; certainty is not available here.
     *
     * [cause] is the cause of the pause this one repeats. A pause sent again after a
     * dropped connection keeps AUDIO_FOCUS when an interruption made it, so it does not
     * cancel the resume that interruption is owed.
     *
     * @throws CommandNotSentException when a newer play or pause for the player was
     *   issued while it waited to retry, so the pause was not sent.
     */
    suspend fun pauseConfirmed(playerId: String, cause: PlaybackIntentCause = PlaybackIntentCause.LISTENER)
    suspend fun playPause(playerId: String)
    fun notifyPlaybackIntent(playerId: String, willPlay: Boolean)

    /**
     * Register the gate consulted before a play command is sent, or pass null to
     * remove it. Used by the phone-as-speaker output so audio focus is decided
     * BEFORE the server is told to start streaming: the decision cannot be taken
     * after the command, because the server then opens a stream and the output
     * starts feeding it.
     */
    fun registerLocalPlaybackGate(gate: LocalPlaybackGate?)
    /**
     * Whether this queue item is filtered out of the active queue, because its artist is
     * blocked or suppressed. MA cannot remove items the player already holds, so screens
     * that walk the queue skip them with this instead of assuming they are gone.
     */
    fun isQueueItemFiltered(item: QueueItem): Boolean

    fun isArtistUriBlocked(artistUri: String): Boolean
    fun isArtistBlocked(artistName: String, artistUri: String): Boolean
    fun hasBlockedArtists(): Boolean
    suspend fun next(playerId: String)

    /**
     * Move on without reading anything into it.
     *
     * For callers that have already recorded what the listener meant, so the
     * move itself must not be filed as a second, weaker signal.
     */
    suspend fun skipWithoutSignal(playerId: String)
    suspend fun previous(playerId: String)

    /**
     * Next ([forward]) or previous from an external control: the media session (headphones, lock
     * screen, watch, widget, Android Auto, the car) or a Sendspin-routed media key. On an audiobook
     * or a podcast episode it follows the user's external skip setting, which can turn it into a
     * seek within the item. The seek applies only to the selected player, whose queue and
     * position the repository holds; for any other player it is [next] or [previous], as it is
     * whenever the setting does not apply. The app's own buttons call [next] and [previous]
     * directly and are not affected by the setting.
     */
    suspend fun externalSkip(playerId: String, forward: Boolean)

    /**
     * The current item of [playerId]'s queue, or null when the queue the repository holds is not
     * that player's: another player is selected, or the selection just moved and the new queue
     * has not arrived yet.
     */
    fun currentItemOfPlayer(playerId: String): QueueItem?
    suspend fun seek(playerId: String, position: Double)
    /**
     * Synchronous optimistic volume update. Suppresses server echoes until the
     * server confirms the value (prevents UI flicker). [holdMs] overrides the
     * default confirmation cap (0 = default). [sticky] keeps preserving the value
     * until the cap even AFTER a matching confirm — used for the car-audio restore,
     * where the player is idle and a late/out-of-order stale server volume must not
     * bounce the slider back to the pinned 100%.
     */
    fun applyVolumeOptimistic(playerId: String, volumeLevel: Int, holdMs: Long = 0L, sticky: Boolean = false)
    suspend fun setVolume(playerId: String, volumeLevel: Int)
    suspend fun setGroupVolume(parentId: String, volume: Int)
    fun updateGroupMemberOffset(parentId: String, memberId: String, volume: Int)
    suspend fun toggleMute(playerId: String, muted: Boolean)
    suspend fun setPower(playerId: String, powered: Boolean)
    suspend fun updatePlayerIcon(playerId: String, icon: String)
    suspend fun renamePlayer(playerId: String, name: String)
    suspend fun getPlayerConfig(playerId: String): PlayerConfig?
    suspend fun savePlayerConfig(playerId: String, values: Map<String, Any>)
    fun updateCurrentTrackFavorite(favorite: Boolean)
    fun setQueueFilterMode(playerId: String, mode: QueueFilterMode)

    /**
     * Sets [mode] ahead of the `play_media` that delivers a generated list, so plays reported
     * before its answer are already attributed to it. Unlike [setQueueFilterMode] it does not
     * filter the queue, which still holds the listener's own tracks until the server takes the
     * new list; call [commitQueueFilterMode] once it has, or [revertQueueFilterMode] with the
     * returned previous mode if it refused.
     *
     * [delivered] are the tracks the list holds, when the app chose them. They let a reconnect
     * keep the mode only while the queue still plays that list; without them (a server radio)
     * the mode does not survive a reconnect. [name] is the title of the list, when it has one;
     * it is kept with the list and gone with it (see [generatedQueue]).
     */
    fun prepareQueueFilterMode(
        playerId: String,
        mode: QueueFilterMode,
        delivered: List<Track> = emptyList(),
        name: String? = null,
    ): QueueFilterMode?

    /**
     * The list the app generated for the queue under [mode], or null when [isGeneratedQueue] is
     * false. Nothing else keeps the name or the tracks of a generated list, so both are gone as
     * soon as the queue no longer plays it.
     */
    fun generatedQueue(playerId: String, mode: QueueFilterMode): GeneratedQueue?

    /**
     * Whether the queue still plays a list the app generated under [mode]. False once the app
     * played, cleared or transferred something else on it, once the queue's own updates showed
     * that it left the list (replaced by another client, emptied, a track of another origin
     * playing), and while the connection is down. Until an update has shown a track of the list
     * as the current item, the answer rests on the app's own bookkeeping alone.
     */
    fun isGeneratedQueue(playerId: String, mode: QueueFilterMode): Boolean

    /**
     * Marks the queue as holding no generated list, but only when its mode is [mode]. For a
     * command that takes one kind of generated list off a queue and must leave the others alone.
     */
    fun endGeneratedQueue(playerId: String, mode: QueueFilterMode)

    /**
     * Adds [tracks] to the list the app generated for the queue, after they were appended to
     * it. Nothing happens when the queue no longer holds a generated list.
     */
    fun extendGeneratedQueue(playerId: String, tracks: List<Track>)

    /** Filters the queue under the mode [prepareQueueFilterMode] set, now that it holds the list. */
    fun commitQueueFilterMode(playerId: String)

    /** Puts back the mode a [prepareQueueFilterMode] replaced, after the server refused the list. */
    fun revertQueueFilterMode(playerId: String, previous: QueueFilterMode?)
    fun notifyQueueReplacement(queueId: String)

    /**
     * Takes back a [notifyQueueReplacement] whose replace the server refused, so the track that
     * keeps playing is recorded normally when it ends.
     */
    fun withdrawQueueReplacement(queueId: String)

    /** Returns player-provider instances that expose the CREATE_GROUP_PLAYER feature. */
    suspend fun getGroupCapableProviders(): List<GroupProviderOption>
    suspend fun createGroupPlayer(provider: String, name: String, memberIds: List<String>)
    suspend fun setGroupMembers(targetPlayerId: String, addIds: List<String>? = null, removeIds: List<String>? = null)
    suspend fun removeGroupPlayer(playerId: String)
    /** Break any protocol-level sync this player is currently part of. */
    suspend fun ungroupPlayer(playerId: String)
    suspend fun ungroupPlayers(playerIds: List<String>)
}
