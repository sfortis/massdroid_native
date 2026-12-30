package net.asksakis.massdroidv2.data.musicbrainz

import javax.inject.Inject
import javax.inject.Singleton

/** MusicBrainz as every resolver asks it: one address, one pace and one reading of its answers. */
@Singleton
class MusicBrainzClient @Inject constructor(
    private val http: MetadataHttpClient,
    private val rateLimiter: MusicBrainzRateLimiter,
) {

    /**
     * One GET through the shared gate. A 503 holds every caller off, because the limit is per
     * address and the background enrichment runs at the same time. [priority] is for a screen
     * that waits for the answer. Blocking after the gate: call it off the main thread.
     */
    suspend fun get(url: String, priority: Boolean): Fetched {
        rateLimiter.acquire(priority = priority)
        val fetched = http.fetch(url)
        when {
            fetched is Fetched.Body -> rateLimiter.noteSuccess()
            fetched is Fetched.Failed && fetched.rateLimited -> rateLimiter.backOff(fetched.retryAfterSeconds)
            // A query MusicBrainz cannot parse. Asking again gives the same answer.
            fetched is Fetched.Failed && fetched.code == HTTP_BAD_REQUEST -> return Fetched.Missing
        }
        return fetched
    }

    companion object {
        const val BASE = "https://musicbrainz.org/ws/2"
        private const val HTTP_BAD_REQUEST = 400

        /**
         * [text] for a quoted Lucene phrase. A `"` or `\` in an artist or track name ended the
         * phrase early, and MusicBrainz answered 400 to the broken query.
         */
        fun phrase(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"")

        /**
         * Cache identity of an artist: the MusicBrainz id when we have one, otherwise the name.
         * Keying everything by name would make two different artists sharing a name share one cache
         * entry, which is the very thing the id is here to prevent.
         */
        fun artistCacheKey(artistName: String, mbid: String?): String =
            mbid?.trim()?.takeIf { it.isNotEmpty() } ?: artistName.trim().lowercase()
    }
}
