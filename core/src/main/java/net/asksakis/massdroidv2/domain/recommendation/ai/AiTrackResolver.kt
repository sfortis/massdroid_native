package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiCacheTtl
import net.asksakis.massdroidv2.data.ai.db.AiTrackResolutionEntity
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.LIBRARY_URI_PREFIX
import net.asksakis.massdroidv2.domain.recommendation.normalizeArtistKey
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.SearchScope
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named

/**
 * Finds the track the model named on the Music Assistant server. It searches the library first
 * and every provider second, which is the order the app's own search uses, and accepts only a
 * strict match on artist and title ([matchPick]). The answer is cached per server, "not found"
 * included.
 */
class AiTrackResolver @Inject constructor(
    private val musicRepository: MusicRepository,
    private val aiCacheDao: AiCacheDao,
    /** Stamped on every row; a not-found row written by another version is searched again. */
    @Named(APP_VERSION_CODE) private val appVersionCode: Long,
) {
    /**
     * The track, or null when the server has none. With no [serverId] the cache is neither read
     * nor written. A search that fails or runs out of time counts as "not found" for this call
     * and is not cached.
     *
     * [budgetMs] bounds the whole call, both searches included. A call that runs out of it gives
     * null and caches nothing. Without it each search has its own limit.
     */
    suspend fun resolve(
        serverId: String?,
        artist: String,
        title: String,
        nowMs: Long,
        budgetMs: Long? = null,
        altTitle: String? = null,
    ): Track? {
        val artistKey = normalizeArtistKey(artist)
        val titleKey = exactTitleKey(title)
        if (artistKey.isEmpty() || titleKey.isEmpty()) return null
        val alt = altTitle?.takeIf { exactTitleKey(it).let { key -> key.isNotEmpty() && key != titleKey } }
        val pick = Pick(serverId, artist, title, alt, artistKey, titleKey)
        if (budgetMs == null) return lookUp(pick, nowMs)
        var answered = false
        return withTimeoutOrNull(budgetMs) { lookUp(pick, nowMs).also { answered = true } }
            .also { if (!answered) Log.d(TAG, "resolved: nothing within $budgetMs ms") }
    }

    private suspend fun lookUp(pick: Pick, nowMs: Long): Track? {
        val cached = readCache(pick)?.takeIf { AiCacheTtl.isFresh(it, nowMs) && stillAnswers(it, pick) }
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
        // The artist word is left to a pick with no other spelling: that search is the likelier hit.
        val byTitle = search(pick.artist, pick.title, if (pick.altTitle == null) TITLE_SEARCH else TITLE_SEARCH_WITH_ALT)
        // The other spelling is searched only when the title found nothing, among the providers
        // only and with no extra query. Its answer is stored under the title, so the next mix
        // that names the title finds it at once.
        val byAlt = if (byTitle.track == null) pick.altTitle?.let { search(pick.artist, it, ALT_SEARCH) } else null
        // A transliteration has no fixed word breaks, so the other spelling may differ by spaces alone.
        val spaced = if (byTitle.track == null && byAlt?.track == null) {
            pick.altTitle?.let { alt -> matchSpacedTitle(pick.artist, alt, byTitle.seen + byAlt?.seen.orEmpty()) }
        } else {
            null
        }
        val strict = byTitle.track ?: byAlt?.track ?: spaced
        // An artist spelled slightly differently is the last resort, after every search of the pick.
        val found = strict
            ?: matchArtistSpelling(pick.artist, pick.title, byTitle.seen)
            ?: pick.altTitle?.let { alt -> byAlt?.let { matchArtistSpelling(pick.artist, alt, it.seen) } }
        if (strict == null && (byTitle.failed || byAlt?.failed == true)) {
            // The search that failed may have held the exact artist, so neither "not found" nor
            // a spelling match is stored. A spelling match still plays in this mix.
            Log.d(TAG, if (found == null) "resolved: search failed" else "resolved by the artist's spelling, not stored: a search failed")
            return found
        }
        Log.d(TAG, if (found == null) "resolved: not found" else if (strict == null) "resolved by the artist's spelling" else "resolved")
        writeCache(pick, found, nowMs)
        return found
    }

    /**
     * Whether a fresh row still answers the pick. A found row does when the current matcher
     * ([MATCHER_VERSION]) accepted it, because an older one may have taken another recording. A
     * not-found row does only when this version of the app wrote it, because a newer matcher or
     * prompt may find the track, and when it already tried the other spelling the pick carries now.
     */
    private fun stillAnswers(row: AiTrackResolutionEntity, pick: Pick): Boolean =
        if (row.uri != null) {
            row.appVersion % MATCHER_VERSIONS == MATCHER_VERSION
        } else {
            row.appVersion == writerVersion && (pick.altTitleKey == null || row.altTitleKey == pick.altTitleKey)
        }

    /**
     * What a row is stamped with: the app's versionCode and [MATCHER_VERSION]. Debug builds
     * share one versionCode, so a change of the matcher between releases needs its own number.
     */
    private val writerVersion: Long = appVersionCode * MATCHER_VERSIONS + MATCHER_VERSION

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

    /**
     * What the searches of one title gave: the strict match ([matchPick]) or none, every result
     * they returned, for the spelling pass ([matchArtistSpelling]), and whether one failed.
     *
     * Each scope of the plan is searched in turn. One more search may follow, at most one per title:
     * - when nothing matched and the title carries a part number, the title without it
     *   ([titleWithoutPartNumber]), because a provider lists "Pt. 1" where the model wrote
     *   "Part One";
     * - otherwise, with [SearchPlan.artistWord], when no search failed and no result matched the
     *   pick, not even by the artist's spelling, the longest word of the artist with the title
     *   ([artistSearchWord]), because a provider's search does not forgive a misspelled first
     *   name ("Costas" for "Kostas"). It answers such a query with unrelated tracks, or with none.
     */
    private suspend fun search(artist: String, title: String, plan: SearchPlan): SearchAnswer {
        var failed = false
        val seen = mutableListOf<MatchCandidate<Track>>()
        suspend fun tryQuery(query: String, scope: SearchScope): Track? {
            val tracks = timedSearch(query, scope)
            if (tracks == null) {
                failed = true
                return null
            }
            val candidates = tracks.map(::candidateOf)
            seen += candidates
            return matchPick(artist, title, candidates)?.also { Log.d(TAG, "resolved in $scope") }
        }
        for (scope in plan.scopes) tryQuery("$artist $title", scope)?.let { return SearchAnswer(it, seen, failed) }
        val extra = titleWithoutPartNumber(title)?.let { "$artist $it" }
            ?: artistSearchWord(artist)
                ?.takeIf { plan.artistWord && !failed && matchArtistSpelling(artist, title, seen) == null }
                ?.let { "$it $title" }
        if (plan.extraQuery && extra != null) tryQuery(extra, SearchScope.ALL)?.let { return SearchAnswer(it, seen, failed) }
        return SearchAnswer(null, seen, failed)
    }

    private suspend fun timedSearch(query: String, scope: SearchScope): List<Track>? {
        val startedNs = System.nanoTime()
        return searchTracks(query, scope).also {
            Log.d(TAG, "search $scope: ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)} ms, ${it?.size} tracks")
        }
    }

    private fun candidateOf(track: Track) =
        MatchCandidate(track, titleWithVersion(track.name, track.version), creditedNames(track), leadNames(track))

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
            altTitleKey = pick.altTitleKey,
            appVersion = writerVersion,
            duration = found?.duration,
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

    private class Pick(
        val serverId: String?,
        val artist: String,
        val title: String,
        val altTitle: String?,
        val artistKey: String,
        val titleKey: String,
    ) {
        val altTitleKey: String? = altTitle?.let(::exactTitleKey)
    }

    private class SearchAnswer(val track: Track?, val seen: List<MatchCandidate<Track>>, val failed: Boolean)

    /**
     * Which scopes a title is searched in, whether one extra query may follow, and whether that
     * query may be the artist word.
     */
    private class SearchPlan(val scopes: List<SearchScope>, val extraQuery: Boolean, val artistWord: Boolean = extraQuery)

    /** Tells "the server has no such track" (a null [track]) from a call that ran out of time. */
    private class Fetched(val track: Track?)

    companion object {
        /** The qualifier of the app's versionCode, provided by the AI module. */
        const val APP_VERSION_CODE = "app_version_code"

        private const val TAG = "AiMix"

        /**
         * Raised with every change of the match or the searches, so a not-found row written by
         * the older rules is searched again. See [writerVersion].
         */
        internal const val MATCHER_VERSION = 4L
        private const val MATCHER_VERSIONS = 1000L

        init {
            check(MATCHER_VERSION in 1 until MATCHER_VERSIONS) { "MATCHER_VERSION must stay below MATCHER_VERSIONS" }
        }

        private val TITLE_SEARCH = SearchPlan(listOf(SearchScope.LIBRARY, SearchScope.ALL), extraQuery = true)
        private val TITLE_SEARCH_WITH_ALT = SearchPlan(listOf(SearchScope.LIBRARY, SearchScope.ALL), extraQuery = true, artistWord = false)
        private val ALT_SEARCH = SearchPlan(listOf(SearchScope.ALL), extraQuery = false)
        private const val SEARCH_LIMIT = 10

        /**
         * One search, or the check of a cached library track, may take this long. A provider
         * that hangs must not hold the mix; the track is skipped.
         */
        private const val SEARCH_TIMEOUT_MS = 8_000L
    }
}

/** The shortest artist word [artistSearchWord] uses; a shorter one finds too many other artists. */
private const val MIN_ARTIST_SEARCH_WORD = 5

/**
 * The longest word of an artist of several words, for a search that does without the rest
 * ("Charitodiplomenos" for "Costas Charitodiplomenos"), or null when there is no such word.
 */
private fun artistSearchWord(artist: String): String? {
    val words = artist.split(' ').map { it.trim() }.filter { it.isNotEmpty() }
    if (words.size < 2) return null
    return words.maxByOrNull { it.length }?.takeIf { it.length >= MIN_ARTIST_SEARCH_WORD }
}

/** The names a result may be matched by: each credited artist, and the joined string for a name that holds a comma. */
private fun creditedNames(track: Track): List<String> =
    track.artistNames.split(",").map { it.trim() } + track.artistNames + track.primaryArtistName

/**
 * The names of the first credited artist: the first name of the credit, and the primary artist.
 * A name that itself holds a comma ("Crosby, Stills & Nash") is matched through the whole credit
 * of a track that credits it alone.
 */
private fun leadNames(track: Track): List<String> =
    listOf(track.artistNames.substringBefore(",").trim(), track.primaryArtistName) +
        listOfNotNull(track.artistNames.takeIf { "," in it && track.artistUris.size <= 1 })

/**
 * The track of a cached row, or null for a cached "not found". It carries what the search gave
 * when the row was written, every credited artist included, so the local rules judge a cached
 * answer exactly as they judged the fresh one.
 */
private fun cachedTrack(row: AiTrackResolutionEntity): Track? {
    val uri = row.uri ?: return null
    val primary = row.artistName.orEmpty()
    return namedTrack(uri, primary, row.title.orEmpty(), row.artistUri, row.artistNames ?: primary, row.artistUris).copy(duration = row.duration)
}

/** A track known by its uri and names only, which is all the queue needs. */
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
