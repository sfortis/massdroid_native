package net.asksakis.massdroidv2.service

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.DeviceInfo
import net.asksakis.massdroidv2.domain.player.ROCKER_VOLUME_STEP
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.BitmapLoader
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import net.asksakis.massdroidv2.auto.AaMetrics
import net.asksakis.massdroidv2.auto.AutoBrowseExtras
import net.asksakis.massdroidv2.domain.model.Chapter
import net.asksakis.massdroidv2.domain.model.displayName

/**
 * Synchronous BitmapLoader that decodes artwork immediately.
 * Avoids the async decode race in Media3's default CacheBitmapLoader
 * which uses reference equality on cloned byte arrays (cache always misses).
 */
@OptIn(UnstableApi::class)
class SyncBitmapLoader : BitmapLoader {
    override fun supportsMimeType(mimeType: String): Boolean = true

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        return try {
            val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size)
            if (bitmap != null) Futures.immediateFuture(bitmap)
            else Futures.immediateFailedFuture(IllegalArgumentException("Cannot decode bitmap"))
        } catch (e: Exception) {
            Futures.immediateFailedFuture(e)
        }
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        return Futures.immediateFailedFuture(UnsupportedOperationException("URI loading not supported"))
    }
}

data class QueueEntry(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val artworkUri: Uri? = null,
)

fun String.toStableLongId(): Long {
    var hash = 1125899906842597L
    for (char in this) {
        hash = 31L * hash + char.code.toLong()
    }
    return hash
}

/**
 * Immutable description of the current playback state pushed to AA. Position is intentionally not
 * part of the snapshot; it is kept separately so position-only updates do not rebuild the queue.
 */
data class AutoPlaybackSnapshot(
    val isPlaying: Boolean,
    val audioFlowing: Boolean,
    val queueItemId: String?,
    val trackUri: String?,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val currentIndex: Int,
    val artworkData: ByteArray?,
    // Car (AAOS) only: a content:// artworkUri the car media center can load itself
    // (it ignores artworkData bytes). Null on phone/TV/AA, which use artworkData.
    val artworkUri: Uri? = null,
    val volumeLevel: Int,
    val isMuted: Boolean,
    val isRemotePlayback: Boolean,
    // Non-empty only for the current audiobook: chapters are seek targets within
    // the single playable item, surfaced to AA as the queue/timeline so the user
    // can see and jump between them.
    val chapters: List<Chapter> = emptyList(),
    // The browse ids the playing screen links its album and artist lines to (#86); null where
    // there is nothing to open, see CarNowPlayingLinks.
    val albumLinkId: String? = null,
    val artistLinkId: String? = null,
    // True while an external next or previous on the current item is a seek (#94). The session
    // then reports REPEAT_MODE_ALL, see RemoteControlPlayer.getState.
    val externalSeekMode: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AutoPlaybackSnapshot) return false
        return isPlaying == other.isPlaying &&
            audioFlowing == other.audioFlowing &&
            queueItemId == other.queueItemId &&
            trackUri == other.trackUri &&
            title == other.title &&
            artist == other.artist &&
            album == other.album &&
            durationMs == other.durationMs &&
            currentIndex == other.currentIndex &&
            artworkUri == other.artworkUri &&
            volumeLevel == other.volumeLevel &&
            isMuted == other.isMuted &&
            isRemotePlayback == other.isRemotePlayback &&
            chapters == other.chapters &&
            albumLinkId == other.albumLinkId &&
            artistLinkId == other.artistLinkId &&
            externalSeekMode == other.externalSeekMode &&
            ((artworkData == null && other.artworkData == null) ||
                (artworkData != null && other.artworkData != null &&
                    artworkData.contentEquals(other.artworkData)))
    }

    override fun hashCode(): Int {
        var r = isPlaying.hashCode()
        r = 31 * r + audioFlowing.hashCode()
        r = 31 * r + (queueItemId?.hashCode() ?: 0)
        r = 31 * r + (trackUri?.hashCode() ?: 0)
        r = 31 * r + title.hashCode()
        r = 31 * r + artist.hashCode()
        r = 31 * r + album.hashCode()
        r = 31 * r + durationMs.hashCode()
        r = 31 * r + currentIndex
        r = 31 * r + (artworkData?.size ?: 0)
        r = 31 * r + (artworkUri?.hashCode() ?: 0)
        r = 31 * r + volumeLevel
        r = 31 * r + isMuted.hashCode()
        r = 31 * r + isRemotePlayback.hashCode()
        r = 31 * r + chapters.hashCode()
        r = 31 * r + (albumLinkId?.hashCode() ?: 0)
        r = 31 * r + (artistLinkId?.hashCode() ?: 0)
        r = 31 * r + externalSeekMode.hashCode()
        return r
    }

    companion object {
        val Empty = AutoPlaybackSnapshot(
            isPlaying = false, audioFlowing = false, queueItemId = null, trackUri = null,
            title = "", artist = "", album = "",
            durationMs = 0L, currentIndex = 0, artworkData = null,
            volumeLevel = 0, isMuted = false, isRemotePlayback = true,
            chapters = emptyList(),
        )
    }
}

data class AutoQueueSnapshot(
    val queueId: String?,
    val entries: List<QueueEntry>,
) {
    companion object {
        val Empty = AutoQueueSnapshot(queueId = null, entries = emptyList())
    }
}

@OptIn(UnstableApi::class)
class RemoteControlPlayer(
    looper: Looper,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onNext: () -> Unit,
    private val onPrevious: () -> Unit,
    private val onSeekToMediaItem: (Int) -> Unit,
    private val onSeek: (Long) -> Unit,
    private val onVolumeUp: () -> Unit = {},
    private val onVolumeDown: () -> Unit = {},
    private val onVolumeSet: (Int) -> Unit = {},
    /** The package of the controller whose command is being handled, for the log. */
    private val commandSource: () -> String? = { null },
) : SimpleBasePlayer(looper) {

    private var playback: AutoPlaybackSnapshot = AutoPlaybackSnapshot.Empty
    private var queue: AutoQueueSnapshot = AutoQueueSnapshot.Empty
    private var positionMs: Long = 0L
    private var playlist: ImmutableList<MediaItemData> = ImmutableList.of()
    private var loggedState: Pair<Int, Boolean>? = null

    fun updatePlayback(snapshot: AutoPlaybackSnapshot, positionMs: Long) {
        this.positionMs = positionMs.coerceAtLeast(0L)
        if (snapshot == playback) return
        val rebuildPlaylist = snapshot.playlistContentDiffersFrom(playback)
        playback = snapshot
        logStateChange()
        if (rebuildPlaylist) playlist = buildPlaylist()
        AaMetrics.onUpdateState()
        AaMetrics.onInvalidate()
        invalidateState()
    }

    fun updateQueue(snapshot: AutoQueueSnapshot) {
        if (snapshot == queue) return
        queue = snapshot
        playlist = buildPlaylist()
        AaMetrics.onInvalidate()
        invalidateState()
    }

    /** One-shot position publish for explicit seeks while periodic Media3 updates are disabled. */
    fun publishPosition(positionMs: Long) {
        this.positionMs = positionMs.coerceAtLeast(0L)
        AaMetrics.onInvalidate()
        invalidateState()
    }

    /** Keep AA's internal clock aligned with MA elapsed without notifying controllers. */
    fun syncPosition(positionMs: Long) {
        this.positionMs = positionMs.coerceAtLeast(0L)
    }

    /**
     * For an audiobook the AA timeline is the chapter list, so "current item" is
     * the chapter containing the whole-book position (positionMs), not the MA
     * queue index. Falls back to the queue index when there are no chapters.
     */
    private fun activeChapterIndex(): Int {
        val chapters = playback.chapters
        if (chapters.isEmpty()) return playback.currentIndex
        val posSec = positionMs / 1000.0
        return chapters.indexOfLast { posSec + CHAPTER_EPSILON_S >= it.start }.coerceAtLeast(0)
    }

    override fun getState(): State {
        val chaptered = playback.chapters.isNotEmpty()
        val rawIndex = if (chaptered) activeChapterIndex() else playback.currentIndex
        val effectiveIndex = rawIndex.coerceIn(0, (playlist.size - 1).coerceAtLeast(0))
        // AA renders the progress bar as position-within-current-item. With a
        // chapter timeline the current item is one chapter, so report the
        // position relative to that chapter's start (the per-item duration in
        // buildPlaylist is the chapter length); otherwise the whole-book position.
        val contentPosition = if (chaptered) {
            val startMs = ((playback.chapters.getOrNull(effectiveIndex)?.start ?: 0.0) * 1000).toLong()
            (positionMs - startMs).coerceAtLeast(0L)
        } else {
            positionMs
        }
        val playbackType = if (playback.isRemotePlayback) {
            DeviceInfo.PLAYBACK_TYPE_REMOTE
        } else {
            DeviceInfo.PLAYBACK_TYPE_LOCAL
        }

        val commandsBuilder = Player.Commands.Builder()
            .addAll(
                COMMAND_PLAY_PAUSE,
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                COMMAND_SEEK_TO_MEDIA_ITEM,
                COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                COMMAND_GET_METADATA,
                COMMAND_GET_CURRENT_MEDIA_ITEM,
                COMMAND_GET_TIMELINE,
                COMMAND_SET_MEDIA_ITEM
            )
        if (playback.isRemotePlayback) {
            commandsBuilder.addAll(
                COMMAND_GET_DEVICE_VOLUME,
                COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS
            )
        }

        AaMetrics.onGetState(currentIndex = effectiveIndex, playlistSize = playlist.size)
        AaMetrics.traceGetState(
            currentIndex = effectiveIndex,
            playlistSize = playlist.size,
            contentPositionMs = positionMs,
            isPlaying = playback.isPlaying
        )
        // State semantics for AA:
        //   IDLE     = nothing to play (no title yet).
        //   BUFFERING = user wants play but audio isn't actually flowing. The AA
        //              host stops the 1x interpolation of the progress bar and
        //              renders a loading indicator. playWhenReady stays true so
        //              the play/pause toggle still reads as "playing".
        //   READY    = nominal playing or paused state. AA interpolates the
        //              position at 1x while playWhenReady is true.
        //
        // This lets seek transitions, track changes, Sendspin re-syncs, and
        // brief network blips all show as a momentary "loading" instead of
        // letting the AA bar march forward against silence.
        val effectiveState = effectiveState()
        // Title the queue/timeline. Media3 maps the player's playlist metadata title to the
        // legacy MediaSessionCompat queue title, which heads the "now playing queue" list and,
        // on some head units (e.g. car MediaController UIs), is what makes the queue button
        // appear at all. The AAOS media center shows the button regardless, but a null title
        // left the queue list unlabelled. Chaptered audiobooks list chapters, not a track queue.
        val playlistMetadata = if (playlist.isEmpty()) {
            MediaMetadata.EMPTY
        } else {
            MediaMetadata.Builder()
                .setTitle(if (chaptered) CHAPTERS_TITLE else UP_NEXT_TITLE)
                .build()
        }
        return State.Builder()
            .setAvailableCommands(commandsBuilder.build())
            .setPlayWhenReady(playback.isPlaying, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(effectiveState)
            .setContentPositionMs(contentPosition)
            .setPlaylist(playlist)
            .setPlaylistMetadata(playlistMetadata)
            .setCurrentMediaItemIndex(effectiveIndex)
            // Media3's BasePlayer drops next on the last item and previous on the first one when
            // the repeat mode is OFF, so the command never reaches handleSeek. While an external
            // press is a seek (#94) the session reports ALL, which makes BasePlayer wrap the
            // index and still send COMMAND_SEEK_TO_NEXT_MEDIA_ITEM or ..._PREVIOUS_..., and
            // handleSeek acts on the command, not on the index. ONE does not work: BasePlayer
            // treats it as OFF for navigation. COMMAND_SET_REPEAT_MODE is not advertised, and the
            // value is never written to the MA queue.
            .setRepeatMode(if (playback.externalSeekMode) REPEAT_MODE_ALL else REPEAT_MODE_OFF)
            // The grid Android draws its volume bar on, and it has to be the grid
            // the hardware keys move in: the system treats one key press as one
            // unit of THIS scale. Advertising the MA scale (0..100) while a press
            // moved 3 made the bar and the real volume disagree on every press.
            // VOLUME_SCALE divides 100 exactly, so a press is one notch and the
            // level it sends is exact; only the number the bar draws is rounded.
            .setDeviceInfo(
                DeviceInfo.Builder(playbackType).setMinVolume(0).setMaxVolume(SESSION_MAX_VOLUME).build()
            )
            .setDeviceVolume(playback.volumeLevel / VOLUME_SCALE)
            .setIsDeviceMuted(playback.isMuted)
            .build()
    }

    private fun effectiveState(): Int = when {
        playback.title.isEmpty() -> STATE_IDLE
        playback.isPlaying && !playback.audioFlowing -> STATE_BUFFERING
        else -> STATE_READY
    }

    /** One line per change of what the session shows, so a field log says what the car and the notification saw. */
    private fun logStateChange() {
        val state = effectiveState() to playback.isPlaying
        if (state == loggedState) return
        loggedState = state
        val name = when (state.first) {
            STATE_IDLE -> "IDLE"
            STATE_BUFFERING -> "BUFFERING"
            else -> "READY"
        }
        Log.i(TAG, "Session state $name, playWhenReady=${state.second}")
    }

    private fun logCommand(command: String) {
        Log.i(TAG, "Session $command from ${commandSource() ?: "an unknown controller"}")
    }

    private fun buildPlaylist(): ImmutableList<MediaItemData> {
        AaMetrics.onPlaylistRebuild()
        // AA host renders the artist field as the subtitle line and ignores MediaMetadata.subtitle,
        // so combine "Artist • Album" inside artist for the Now Playing line. The AAOS playing
        // screen draws the artist field and the album field on two lines of its own, so the
        // automotive build gives the playing item the artist alone; with both packed the album
        // showed twice (#86). The queue rows keep "Artist • Album", their only line under the title.
        val currentArtistLine = if (net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE) {
            playback.artist.takeIf { it.isNotBlank() }
        } else {
            artistLine(playback.artist, playback.album)
        }
        val currentMetadata = MediaMetadata.Builder()
            .setTitle(playback.title)
            .setArtist(currentArtistLine)
            .setAlbumTitle(playback.album)
            .also { b ->
                playback.artworkData?.let { b.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
                // Car: the AAOS media center renders artworkUri, not the bytes.
                playback.artworkUri?.let { b.setArtworkUri(it) }
                // A tap on the artist or the album line opens that page (#86). No displayTitle
                // is set, so the session's description is title, artist, album, and the AAOS
                // media center draws its two lines from it: the subtitle link goes on the artist
                // line and the description link on the album line. The media center links a line
                // only when the item also sets the subtitle or the description, so both are set,
                // and only with both texts present: with one of them blank the active queue item
                // would show the artist where the album belongs. Media3 compares extras only by
                // null, so a link id that changes alone (a provider artist id replaced by the
                // library id) is published with the next metadata change.
                val hasLink = playback.artistLinkId != null || playback.albumLinkId != null
                if (hasLink && playback.artist.isNotBlank() && playback.album.isNotBlank()) {
                    b.setSubtitle(playback.artist)
                    b.setDescription(playback.album)
                }
                AutoBrowseExtras.nowPlayingLinkExtras(
                    subtitleLinkMediaId = playback.artistLinkId,
                    descriptionLinkMediaId = playback.albumLinkId
                )?.let { b.setExtras(it) }
            }
            .build()

        // Audiobook: the timeline IS the chapter list (one playable item, many
        // seek targets). Each chapter is a row with its own length so the AA bar
        // scales per chapter (getState reports chapter-relative position). The
        // book cover (shared byte[]) rides every row.
        val chapters = playback.chapters
        if (chapters.isNotEmpty()) {
            val bookDurationMs = playback.durationMs
            return ImmutableList.copyOf(chapters.mapIndexed { i, ch ->
                val startMs = (ch.start * 1000).toLong()
                val endMs = ch.end?.let { (it * 1000).toLong() }
                    ?: chapters.getOrNull(i + 1)?.let { (it.start * 1000).toLong() }
                    ?: bookDurationMs
                val durMs = (endMs - startMs).coerceAtLeast(0L)
                val title = ch.displayName(i)
                val meta = MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(playback.title.ifEmpty { null })
                    .also { b ->
                        playback.artworkData?.let { b.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
                        playback.artworkUri?.let { b.setArtworkUri(it) }
                    }
                    .build()
                val id = "${playback.trackUri.orEmpty()}#ch$i".toStableLongId()
                val item = MediaItem.Builder().setMediaId(id.toString()).setMediaMetadata(meta).build()
                MediaItemData.Builder(id)
                    .setMediaItem(item)
                    .setMediaMetadata(meta)
                    .setDurationUs(if (durMs > 0) durMs * 1000 else C_TIME_UNSET)
                    .build()
            })
        }

        val entries = queue.entries
        // The now-playing metadata (currentMetadata) is the single source of truth for
        // the current track and comes from the playback snapshot. The playlist entries
        // come from a separate queueItems snapshot, so playback.currentIndex and the
        // entries list can momentarily diverge during queue churn. Clamp activeIdx the
        // same way getState() clamps currentMediaItemIndex, so the item the car reads as
        // "current" always carries the live title instead of a stale entry's metadata.
        val activeIdx = playback.currentIndex.coerceIn(0, (entries.size - 1).coerceAtLeast(0))
        if (entries.isNotEmpty()) {
            return ImmutableList.copyOf(entries.mapIndexed { index, entry ->
                val meta = if (index == activeIdx) currentMetadata else {
                    MediaMetadata.Builder()
                        .setTitle(entry.title)
                        .setArtist(artistLine(entry.artist, entry.album))
                        .setAlbumTitle(entry.album.ifEmpty { null })
                        .setArtworkUri(entry.artworkUri)
                        .build()
                }
                val durMs = if (index == activeIdx && playback.durationMs > 0) {
                    playback.durationMs
                } else {
                    entry.durationMs
                }
                val item = MediaItem.Builder()
                    .setMediaId(entry.id.toString())
                    .setMediaMetadata(meta)
                    .build()
                MediaItemData.Builder(entry.id)
                    .setMediaItem(item)
                    .setMediaMetadata(meta)
                    .setDurationUs(if (durMs > 0) durMs * 1000 else C_TIME_UNSET)
                    .build()
            })
        }
        if (playback.title.isNotEmpty()) {
            val singleId = playback.stableSingleItemId()
            val item = MediaItem.Builder()
                .setMediaId(singleId.toString())
                .setMediaMetadata(currentMetadata)
                .build()
            return ImmutableList.of(
                MediaItemData.Builder(singleId)
                    .setMediaItem(item)
                    .setMediaMetadata(currentMetadata)
                    .setDurationUs(if (playback.durationMs > 0) playback.durationMs * 1000 else C_TIME_UNSET)
                    .build()
            )
        }
        return ImmutableList.of()
    }

    private fun AutoPlaybackSnapshot.playlistContentDiffersFrom(other: AutoPlaybackSnapshot): Boolean {
        return trackUri != other.trackUri ||
            queueItemId != other.queueItemId ||
            title != other.title ||
            artist != other.artist ||
            album != other.album ||
            durationMs != other.durationMs ||
            currentIndex != other.currentIndex ||
            chapters != other.chapters ||
            albumLinkId != other.albumLinkId ||
            artistLinkId != other.artistLinkId ||
            !artworkData.sameContentAs(other.artworkData)
    }

    private fun ByteArray?.sameContentAs(other: ByteArray?): Boolean = when {
        this === other -> true
        this == null || other == null -> false
        else -> contentEquals(other)
    }

    private fun AutoPlaybackSnapshot.stableSingleItemId(): Long {
        val key = listOf(trackUri.orEmpty(), title, artist, album, durationMs.toString()).joinToString("|")
        return key.toStableLongId()
    }

    /**
     * Compose the subtitle line shown by the AA host. The host renders MediaMetadata.artist as
     * the second-line label and ignores MediaMetadata.subtitle, so we pack "Artist • Album"
     * into artist itself. Returns null when both fields are empty so the line stays clean.
     */
    private fun artistLine(artist: String, album: String): String? {
        val parts = listOfNotNull(
            artist.takeIf { it.isNotBlank() },
            album.takeIf { it.isNotBlank() }
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" • ")
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        logCommand(if (playWhenReady) "play" else "pause")
        if (playWhenReady) onPlay() else onPause()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
        logCommand(
            when (seekCommand) {
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> "next"
                COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> "previous"
                COMMAND_SEEK_TO_MEDIA_ITEM -> "jump to item $mediaItemIndex"
                else -> "seek to ${positionMs}ms"
            }
        )
        when (seekCommand) {
            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> onNext()
            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> onPrevious()
            COMMAND_SEEK_TO_MEDIA_ITEM -> onSeekToMediaItem(mediaItemIndex)
            else -> onSeek(positionMs)
        }
        return Futures.immediateVoidFuture()
    }

    // COMMAND_SET_MEDIA_ITEM is advertised so the car can play a browse item at all, and the
    // browse controller's onAddMediaItems already sends that item to MA. Media3 then hands the
    // same items to the player, which mirrors the MA queue and has nothing to set; without this
    // override SimpleBasePlayer throws on every item the car plays.
    override fun handleSetMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<*> = Futures.immediateVoidFuture()

    /** The notch the advertised grid is currently showing. */
    private fun currentDeviceVolumeNotch(): Int = deviceVolume

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        Log.d(TAG, "handleIncreaseDeviceVolume flags=$flags")
        onVolumeUp()
        return Futures.immediateVoidFuture()
    }

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        Log.d(TAG, "handleDecreaseDeviceVolume flags=$flags")
        onVolumeDown()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceVolume(volume: Int, flags: Int): ListenableFuture<*> {
        Log.d(TAG, "handleSetDeviceVolume volume=$volume flags=$flags")
        // The grid is coarser than the MA scale, so the value we advertise is
        // rounded down. A controller that echoes the number it was shown (rather
        // than asking for a relative change) would otherwise walk the real
        // volume down: 47 shows as 23, and 23 written back means 46. Ignore an
        // absolute set that lands on the notch the player is already on.
        val maVolume = (volume * VOLUME_SCALE).coerceIn(0, MAX_VOLUME)
        if (volume == currentDeviceVolumeNotch()) return Futures.immediateVoidFuture()
        onVolumeSet(maVolume)
        return Futures.immediateVoidFuture()
    }

    companion object {
        private const val TAG = "RemoteControlPlayer"
        private const val C_TIME_UNSET = Long.MIN_VALUE + 1
        internal const val MAX_VOLUME = 100
        /**
         * MA units per notch of the MediaSession volume grid. Must divide
         * [MAX_VOLUME] exactly and must equal the hardware-rocker step, or the
         * system volume bar drifts away from the real volume as you press.
         */
        internal const val VOLUME_SCALE = ROCKER_VOLUME_STEP
        internal const val SESSION_MAX_VOLUME = MAX_VOLUME / VOLUME_SCALE
        // Queue (timeline) titles surfaced to the car as the playlist metadata title.
        private const val UP_NEXT_TITLE = "Up next"
        private const val CHAPTERS_TITLE = "Chapters"
        // Tolerance so a position sampled at a chapter boundary resolves to that
        // chapter, not the one before it.
        private const val CHAPTER_EPSILON_S = 0.001
    }
}
