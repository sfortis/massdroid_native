package net.asksakis.massdroidv2.data.musicbrainz

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.asksakis.massdroidv2.data.database.PlayHistoryDao
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Artist biographies, with no API key anywhere.
 *
 * Music Assistant only enriches metadata for LIBRARY items - it says so itself
 * ("Metadata can only be updated for library items"), and a provider-only
 * artist therefore arrives with no description, no genres and no MBID at all.
 * On a real library that is 4917 of 5766 artists, so the artist screen was blank
 * for almost everything the listener opened.
 *
 * The chain that fixes it needs no key: MusicBrainz finds the artist BY NAME
 * (measured: 93% of provider-only artists), which yields an MBID, whose
 * relations carry a Wikidata or Wikipedia link, whose article summary is the
 * bio. Measured end to end on that same population: 62%, against 0% today and
 * 81% for Last.fm with a key.
 *
 * The first step is a name search and names are not unique, so the match is
 * only accepted at MusicBrainz's own top score - the same bar
 * [MusicBrainzGenreResolver] uses before it will attach genres to an artist.
 */
@Singleton
class ArtistBioResolver @Inject constructor(
    private val dao: PlayHistoryDao,
    private val json: Json,
    private val rateLimiter: MusicBrainzRateLimiter,
    private val genreResolver: MusicBrainzGenreResolver,
    private val wikipedia: WikipediaSummaries,
) {

    /**
     * The artist's biography, or null when nothing describes them.
     *
     * Answers from cache when it can, including a cached "nothing found", so a
     * screen reopened does not re-walk the chain.
     */
    suspend fun resolve(artistName: String, mbid: String? = null): String? {
        val key = cacheKey(artistName, mbid)
        if (key.isEmpty()) return null
        cached(key)?.let { return it.ifEmpty { null } }
        return withContext(Dispatchers.IO) {
            // The id comes from Music Assistant and goes into a URL path; see validMbidOrNull.
            // A failed call stores nothing: a 503 cached as "no bio" would hide it for 14 days.
            val resolvedMbid = validMbidOrNull(mbid) ?: when (val found = genreResolver.findMbidForBio(artistName)) {
                is Lookup.Found -> found.value
                Lookup.Unavailable -> return@withContext null
                Lookup.Missing, Lookup.Ambiguous -> {
                    store(key, "")
                    return@withContext null
                }
            }
            when (val described = describe(resolvedMbid)) {
                is Described.Text -> described.text.also { store(key, it) }
                is Described.Unsure -> described.text
                Described.Nothing -> null.also { store(key, "") }
                Described.Failed -> null
            }
        }
    }

    /** What [describe] found: a text, an answer that there is none, or no answer at all. */
    private sealed interface Described {
        data class Text(val text: String) : Described

        /** A text to show now but not to store, because a failed call may have hidden a better one. */
        data class Unsure(val text: String) : Described
        data object Nothing : Described
        data object Failed : Described
    }

    private suspend fun cached(key: String): String? {
        val row = try {
            dao.getMusicBrainzTags(key)
        } catch (_: Exception) {
            null
        } ?: return null
        val at = row.bioFetchedAt ?: return null
        val ttl = if (row.bio.isNullOrBlank()) EMPTY_CACHE_MS else CACHE_MS
        if (System.currentTimeMillis() - at > ttl) return null
        return row.bio.orEmpty()
    }

    private suspend fun store(key: String, bio: String) {
        try {
            dao.upsertArtistBio(key, bio, System.currentTimeMillis())
        } catch (e: Exception) {
            Log.w(TAG, "bio cache write failed for '$key': ${e.message}")
        }
    }

    /**
     * What MusicBrainz can say about this artist, best first.
     *
     * The Wikipedia article it links to is a real description. When there is no
     * link - measured at 38% of the artists this route is asked about - the
     * disambiguation comment is the fallback: it is one line, written by an
     * editor to tell namesakes apart ("French cold wave", "1970s African
     * psychedelic band"), and one accurate line beats an empty screen.
     *
     * One request serves both: the artist lookup carries the disambiguation and
     * the relations together.
     */
    private suspend fun describe(mbid: String): Described {
        val body = when (val fetched = mbFetch("$MB_BASE/artist/$mbid?inc=url-rels&fmt=json")) {
            is WikipediaSummaries.Fetched.Body -> fetched.text
            WikipediaSummaries.Fetched.Missing -> return Described.Nothing
            is WikipediaSummaries.Fetched.Failed -> return Described.Failed
        }
        val artist = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return Described.Nothing
        // The disambiguation is not held to the prose threshold: it is meant to be
        // short, and rejecting it for that would defeat the point.
        val disambiguation = artist["disambiguation"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        return when (val summary = wikipedia.summaryFor(artist["relations"]?.jsonArray, MIN_MEANINGFUL_BIO)) {
            is WikipediaSummaries.Summary.Text -> Described.Text(summary.text)
            WikipediaSummaries.Summary.None -> disambiguation?.let { Described.Text(it) } ?: Described.Nothing
            // Whether there is an article is not known: the disambiguation is shown but not
            // stored, so the next open asks Wikipedia again.
            WikipediaSummaries.Summary.Failed -> disambiguation?.let { Described.Unsure(it) } ?: Described.Failed
        }
    }

    /**
     * A MusicBrainz GET through the shared 1 req/s gate; Wikipedia has none. A screen waits
     * for the bio, so it asks with priority. A 503 holds every MusicBrainz caller off, as
     * the other resolvers' do.
     */
    private suspend fun mbFetch(url: String): WikipediaSummaries.Fetched {
        rateLimiter.acquire(priority = true)
        val fetched = wikipedia.fetch(url)
        when {
            fetched is WikipediaSummaries.Fetched.Failed && fetched.rateLimited -> rateLimiter.backOff(fetched.retryAfterSeconds)
            fetched is WikipediaSummaries.Fetched.Body -> rateLimiter.noteSuccess()
        }
        return fetched
    }

    private fun cacheKey(artistName: String, mbid: String?): String =
        mbid?.trim()?.takeIf { it.isNotEmpty() } ?: artistName.trim().lowercase()

    private companion object {
        const val TAG = "ArtistBio"
        const val MB_BASE = "https://musicbrainz.org/ws/2"
        // Wikipedia summaries are stable prose; a miss is retried sooner in case
        // an article appears.
        const val CACHE_MS = 90L * 24 * 60 * 60 * 1000
        const val EMPTY_CACHE_MS = 14L * 24 * 60 * 60 * 1000
        // Below this it is a stub, not a description worth a screen slot.
        const val MIN_MEANINGFUL_BIO = 150
    }
}
