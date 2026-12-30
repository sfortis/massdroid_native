package net.asksakis.massdroidv2.domain.player

import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.QueueState

/** The texts, the cover and the length a player shows for what is playing. Blank when nothing is. */
data class NowPlayingDisplay(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val imageUrl: String? = null,
    val duration: Double = 0.0,
) {
    companion object {
        /**
         * What to show for [player] and its [queue].
         *
         * The texts come together from the first source that has a title: the track of the queue,
         * what the player itself reports (a source outside Music Assistant has no track), then
         * [lastSeen]. Mixing them would put one track's artist or cover under another's title.
         * Only the cover and the length of a queue track may come from its queue item or from
         * the player, which describe the same track.
         *
         * An audiobook names its authors as the artist, and its chapter, when [chapterIndex] is
         * one of them, as the album.
         */
        fun of(
            queue: QueueState?,
            player: Player?,
            lastSeen: NowPlayingDisplay? = null,
            chapterIndex: Int = -1,
        ): NowPlayingDisplay {
            val item = queue?.currentItem
            val track = item?.track
            val media = player?.currentMedia
            if (track == null && media?.title.isNullOrBlank()) return lastSeen ?: NowPlayingDisplay()

            val isAudiobook = track?.mediaType == MediaType.AUDIOBOOK
            val chapters = track?.chapters.orEmpty()
            return NowPlayingDisplay(
                title = track?.name ?: media?.title.orEmpty(),
                artist = track?.authors?.takeIf { isAudiobook && it.isNotEmpty() }?.joinToString(", ")
                    ?: track?.artistNames ?: media?.artist.orEmpty(),
                album = if (isAudiobook && chapterIndex in chapters.indices) {
                    "Chapter ${chapterIndex + 1} of ${chapters.size}"
                } else {
                    track?.albumName ?: media?.album.orEmpty()
                },
                imageUrl = track?.imageUrl ?: item?.imageUrl ?: media?.imageUrl,
                duration = track?.duration ?: item?.duration?.takeIf { it > 0.0 } ?: media?.duration ?: 0.0,
            )
        }
    }
}
