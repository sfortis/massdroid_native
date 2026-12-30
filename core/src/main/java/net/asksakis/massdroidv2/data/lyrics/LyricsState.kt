package net.asksakis.massdroidv2.data.lyrics

/** The lyrics of the playing track, see [LyricsProvider.follow]. */
sealed interface LyricsState {
    /** Nothing plays, or the track just started and has not been asked for yet. */
    data object Pending : LyricsState
    data object Loading : LyricsState
    data class Ready(val content: LyricsProvider.LyricsContent) : LyricsState
    data object Unavailable : LyricsState

    /** Music Assistant did not answer, so the track may still have lyrics. */
    data object Failed : LyricsState
}
