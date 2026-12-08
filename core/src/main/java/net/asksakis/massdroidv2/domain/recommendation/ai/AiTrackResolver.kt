package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiCacheTtl
import net.asksakis.massdroidv2.data.ai.db.AiTrackResolutionEntity
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.normalizeArtistKey
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.SearchScope
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Finds the track the model named on the Music Assistant server. It searches the library first
 * and every provider second, which is the order the app's own search uses, and accepts only a
 * strict match on artist and title ([matchPick]). The answer is cached per server, "not found"
 * included.
 */
class AiTrackResolver @Inject constructor(
    private val musicRepository: MusicRepository,
    private val aiCacheDao: AiCacheDao,
) {
    /**
     * The track, or null when the server has none. With no [serverId] the cache is neither read
     * nor written. A search that fails or runs out of time counts as "not found" for this call
     * and is not cached.
     *
     * [budgetMs] bounds the whole call, both searches included. A call that runs out of it gives
     * null and caches nothing. Without it each search has its own limit.
     */
    suspend fun resolve(serverId: String?, artist: String, title: String, nowMs: Long, budgetMs: Long? = null): Track? {
        val artistKey = normalizeArtistKey(artist)
        val titleKey = exactTitleKey(title)
        if (artistKey.isEmpty() || titleKey.isEmpty()) return null
        val pick = Pick(serverId, artist, title, artistKey, titleKey)
        if (budgetMs == null) return lookUp(pick, nowMs)
        return withTimeoutOrNull(budgetMs) { lookUp(pick, nowMs) }
            .also { if (it == null) Log.d(TAG, "resolved: nothing within $budgetMs ms") }
    }

    private suspend fun lookUp(pick: Pick, nowMs: Long): Track? {
        val cached = readCache(pick)?.takeIf { AiCacheTtl.isFresh(it, nowMs) }
        if (cached != null) {
            val track = cachedTrack(cached) ?: return null
            when (val check = checkCached(cached)) {
                CachedCheck.NotNeeded -> return track
                CachedCheck.Unknown -> return null
                is CachedCheck.Same -> {
                    // The track as the server has it now, so a credit added since the row was written is seen.
                    writeCache(pick, check.track, nowMs)
                    return check.track
                }
                CachedCheck.Changed -> dropCache(pick)
            }
        }
        val answer = search(pick.artist, pick.title) ?: return null
        writeCache(pick, answer.track, nowMs)
        return answer.track
    }

    /**
     * Whether the uri of a cached row still names the track the row was written for. Music
     * Assistant reuses a library id after its item is removed, so `library://track/N` can become
     * another track. A provider uri names one recording for good and is not checked.
     */
    private suspend fun checkCached(row: AiTrackResolutionEntity): CachedCheck {
        val uri = row.uri ?: return CachedCheck.Changed
        if (!uri.startsWith(LIBRARY_URI_PREFIX)) return CachedCheck.NotNeeded
        val current = try {
            withTimeoutOrNull(SEARCH_TIMEOUT_MS) { Fetched(musicRepository.getTrackByUri(uri)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cached track not checked: ${e.javaClass.simpleName}")
            null
        }
        if (current == null) {
            Log.d(TAG, "library uri check: no answer")
            return CachedCheck.Unknown
        }
        val track = current.track
        val same = track != null &&
            normalizeArtistKey(trackFirstArtistName(track)) == normalizeArtistKey(row.artistName.orEmpty()) &&
            exactTitleKey(track.name) == exactTitleKey(row.title.orEmpty())
        Log.d(TAG, if (same) "library uri check: same track" else "library uri check: another track or gone")
        return if (track != null && same) CachedCheck.Same(track) else CachedCheck.Changed
    }

    private sealed interface CachedCheck {
        /** A provider uri, which is not checked. */
        data object NotNeeded : CachedCheck

        /** The library uri still names the track. [track] is the server's current copy. */
        class Same(val track: Track) : CachedCheck

        /** The library uri is gone or names another track. */
        data object Changed : CachedCheck

        /** The server did not answer, and nothing is known. */
        data object Unknown : CachedCheck
    }

    /** The answer of the server, or null when a search failed and no scope gave a match. */
    private suspend fun search(artist: String, title: String): SearchAnswer? {
        var failed = false
        for (scope in SEARCH_ORDER) {
            val startedNs = System.nanoTime()
            val tracks = searchTracks("$artist $title", scope)
            Log.d(TAG, "search $scope: ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)} ms, ${tracks?.size} tracks")
            if (tracks == null) {
                failed = true
                continue
            }
            val match = matchPick(artist, title, tracks.map { MatchCandidate(it, it.name, creditedNames(it)) })
            if (match != null) {
                Log.d(TAG, "resolved in $scope")
                return SearchAnswer(match)
            }
        }
        Log.d(TAG, if (failed) "resolved: search failed" else "resolved: not found")
        return if (failed) null else SearchAnswer(null)
    }

    private suspend fun searchTracks(query: String, scope: SearchScope): List<Track>? =
        try {
            withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                musicRepository.search(query, listOf(MediaType.TRACK), SEARCH_LIMIT, scope).tracks
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "search $scope failed: ${e.javaClass.simpleName}")
            null
        }

    /** The cached row, or null. The cache only saves searches, so a read that fails is a miss. */
    private suspend fun readCache(pick: Pick): AiTrackResolutionEntity? {
        val serverId = pick.serverId ?: return null
        return cacheCall("read") { aiCacheDao.resolution(serverId, pick.artistKey, pick.titleKey) }
    }

    /** Stores the answer, unless the app has moved to another server since the mix began. */
    private suspend fun writeCache(pick: Pick, found: Track?, nowMs: Long) {
        val serverId = pick.serverId ?: return
        if (musicRepository.serverId() != serverId) return
        val row = AiTrackResolutionEntity(
            serverId = serverId,
            artistKey = pick.artistKey,
            titleKey = pick.titleKey,
            uri = found?.uri,
            createdAt = nowMs,
            artistUri = found?.artistUri,
            artistName = found?.let { trackFirstArtistName(it) },
            title = found?.name,
            artistNames = found?.artistNames,
            artistUris = found?.artistUris.orEmpty(),
        )
        cacheCall("write") { aiCacheDao.putResolution(row) }
    }

    private suspend fun dropCache(pick: Pick) {
        val serverId = pick.serverId ?: return
        cacheCall("delete") { aiCacheDao.deleteResolution(serverId, pick.artistKey, pick.titleKey) }
    }

    /** A cache call whose failure must not end a mix that is being built or already plays. */
    private suspend fun <T> cacheCall(what: String, call: suspend () -> T): T? =
        try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cache $what failed: ${e.javaClass.simpleName}")
            null
        }

    private class Pick(val serverId: String?, val artist: String, val title: String, val artistKey: String, val titleKey: String)

    private class SearchAnswer(val track: Track?)

    /** Tells "the server has no such track" (a null [track]) from a call that ran out of time. */
    private class Fetched(val track: Track?)

    companion object {
        private const val TAG = "AiMix"
        private val SEARCH_ORDER = listOf(SearchScope.LIBRARY, SearchScope.ALL)
        private const val SEARCH_LIMIT = 10
        private const val LIBRARY_URI_PREFIX = "library://"

        /**
         * One search, or the check of a cached library track, may take this long. A provider
         * that hangs must not hold the mix; the track is skipped.
         */
        private const val SEARCH_TIMEOUT_MS = 8_000L
    }
}

/** The names a result may be matched by: each credited artist, and the joined string for a name that holds a comma. */
private fun creditedNames(track: Track): List<String> =
    track.artistNames.split(",").map { it.trim() } + track.artistNames + track.primaryArtistName

/**
 * The track of a cached row, or null for a cached "not found". It carries what the search gave
 * when the row was written, every credited artist included, so the local rules judge a cached
 * answer exactly as they judged the fresh one.
 */
private fun cachedTrack(row: AiTrackResolutionEntity): Track? {
    val uri = row.uri ?: return null
    val primary = row.artistName.orEmpty()
    return namedTrack(uri, primary, row.title.orEmpty(), row.artistUri, row.artistNames ?: primary, row.artistUris)
}

/** A track known by its uri and names only, which is all the queue and the local rules need. */
private fun namedTrack(
    uri: String,
    primaryArtist: String,
    title: String,
    artistUri: String?,
    artistNames: String,
    artistUris: List<String>,
): Track =
    Track(
        itemId = "",
        provider = "",
        name = title,
        uri = uri,
        artistNames = artistNames,
        primaryArtistName = primaryArtist,
        artistUri = artistUri,
        artistUris = artistUris,
    )

/** The same shape for a track of the material, with every artist it credits. */
internal fun materialMixTrack(track: MaterialTrack): Track? =
    track.uri?.let { uri ->
        val names = track.creditedNames.ifEmpty { listOf(track.artist) }.joinToString(ARTIST_NAMES_SEPARATOR)
        namedTrack(uri, track.artist, track.title, track.artistUri, names, track.creditedUris)
    }

/** How the repositories join the artist names of a track. */
internal const val ARTIST_NAMES_SEPARATOR = ", "
