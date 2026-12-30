package net.asksakis.massdroidv2.domain.model

/**
 * Where a play came from. Stored as a string so an unrecognised future value read
 * by an older build degrades to [UNKNOWN] instead of failing to parse.
 */
enum class PlayOrigin(val stored: String, val generated: Boolean = false) {
    /** The listener picked this: library, search, an album, a playlist. */
    ORGANIC("organic"),
    /** Served by Smart Mix. */
    SMART_MIX("smart_mix", generated = true),
    /** Served by Genre Radio. */
    GENRE_RADIO("genre_radio", generated = true),
    /** Served by the AI Smart Mix engine. */
    AI_MIX("ai_mix", generated = true),
    /** Predates the column, or the queue's provenance was not known at the time. */
    UNKNOWN("unknown");

    companion object {
        fun from(stored: String?): PlayOrigin =
            entries.firstOrNull { it.stored == stored } ?: UNKNOWN
    }
}
