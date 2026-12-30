package net.asksakis.massdroidv2.data.genre

import net.asksakis.massdroidv2.util.isDue
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.database.ArtistEntity
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.data.database.ArtistGenreEntity
import net.asksakis.massdroidv2.data.database.ArtistIdentityRow
import net.asksakis.massdroidv2.data.database.ArtistNeedingGenres
import net.asksakis.massdroidv2.data.database.GenreEntity
import net.asksakis.massdroidv2.data.database.PlayHistoryDao
import net.asksakis.massdroidv2.data.musicbrainz.GenreOutcome
import net.asksakis.massdroidv2.data.database.TransactionRunner
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.recommendation.canonicalKey
import net.asksakis.massdroidv2.domain.recommendation.genreKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LibraryGenreEnricher @Inject constructor(
    private val musicBrainzGenreResolver: net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver,
    private val dao: PlayHistoryDao,
    private val settingsRepository: net.asksakis.massdroidv2.domain.repository.SettingsRepository,
    private val musicRepository: net.asksakis.massdroidv2.domain.repository.MusicRepository,
    private val transactions: TransactionRunner,
    private val genreSpellings: GenreSpellingResolver,
    private val wsClient: MaWebSocketClient,
    private val namesakeGenreRepair: NamesakeGenreRepair
) {
    data class EnrichmentProgress(
        val total: Int = 0,
        val processed: Int = 0,
        val enriched: Int = 0,
        val isRunning: Boolean = false
    )

    /**
     * Why a run's empty answers were empty. "4/242 enriched" on its own could not
     * say whether MusicBrainz had no tags, did not know the artists, or never
     * answered because it was rate limiting; those call for different reactions.
     */
    private class OutcomeTally {
        private val counts = java.util.EnumMap<GenreOutcome, Int>(GenreOutcome::class.java)
        fun add(outcome: GenreOutcome) { counts[outcome] = (counts[outcome] ?: 0) + 1 }
        fun describe(): String =
            "no tags ${counts[GenreOutcome.NO_GENRES] ?: 0}, not found ${counts[GenreOutcome.NOT_FOUND] ?: 0}, " +
                "unavailable ${counts[GenreOutcome.UNAVAILABLE] ?: 0}, answered before ${counts[GenreOutcome.CACHED_EMPTY] ?: 0}"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var enrichJob: Job? = null
    // Separate from [enrichJob] on purpose. The discovery sweep is bulk work that
    // can run for minutes, while enrichInBackground carries artists the user is
    // looking at RIGHT NOW (a library page, the Discover feed). Sharing one job
    // handle would make the browsing path wait behind the sweep - the queued
    // artists would sit unprocessed until it finished, because nothing restarts
    // processQueue. The MusicBrainz rate limiter still serialises the actual
    // requests, so running both costs no extra traffic.
    private var discoveryJob: Job? = null
    // Also separate: the namesake repair has to run once on every install, and the
    // full run below is skipped whenever a page's enrichInBackground holds enrichJob,
    // which is the usual case right after the app opens.
    private var repairJob: Job? = null
    private val enrichedNames: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pendingQueue = ConcurrentLinkedQueue<Artist>()
    private val _progress = MutableStateFlow(EnrichmentProgress())
    val progress: StateFlow<EnrichmentProgress> = _progress.asStateFlow()

    @Suppress("TooGenericExceptionCaught")
    fun enrichInBackground(artists: List<Artist>) {
        val newArtists = artists.filter { it.name.trim().let { n -> n.isNotBlank() && n !in enrichedNames } }
        if (newArtists.isEmpty()) return
        pendingQueue.addAll(newArtists)
        if (enrichJob?.isActive == true) return
        enrichJob = scope.launch {
            try {
                processQueue()
            } catch (e: Exception) {
                Log.e(TAG, "Background enrichment failed", e)
            }
        }
    }

    private suspend fun processQueue() {
        dao.backfillArtistGenres()
        Log.d(TAG, "Backfill completed")
        var enriched = 0
        var total = 0
        val tally = OutcomeTally()
        while (true) {
            val artist = pendingQueue.poll() ?: break
            val name = artist.name.trim()
            if (name.isBlank() || name in enrichedNames) continue
            total++
            try {
                // The resolver answers from its own cache when it can, and the
                // MusicBrainz rate limiter only paces real calls.
                val answer = musicBrainzGenreResolver.resolveDetailed(name, artist.mbid)
                enrichedNames += name
                tally.add(answer.outcome)
                if (answer.genres.isNotEmpty()) {
                    writeArtistGenres(artist, answer.genres)
                    enriched++
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to enrich ${artist.name}: ${e.message}")
            }
        }
        if (total > 0) {
            Log.d(TAG, "Background enrichment done: $enriched/$total enriched (${tally.describe()})")
        }
    }

    /** Gap walk: the DB row is already there, only the genres are missing. */
    private suspend fun writeArtistGenres(artistName: String, genres: List<String>) {
        val uris = dao.getArtistUrisByName(artistName)
        if (uris.isEmpty()) return
        for (genre in genreSpellings.spellingsToStore(genres)) {
            dao.insertGenre(GenreEntity(name = genre))
            for (uri in uris) {
                dao.insertArtistGenre(ArtistGenreEntity(artistUri = uri, genreName = genre))
            }
        }
    }

    private suspend fun writeArtistGenres(artist: Artist, genres: List<String>) {
        val primaryUri = artist.canonicalKey() ?: return
        dao.insertArtist(ArtistEntity(uri = primaryUri, name = artist.name, mbid = artist.mbid))
        artist.mbid?.let { dao.setArtistMbidIfMissing(artist.name, it) }
        val allUris = dao.getArtistUrisByName(artist.name).toMutableSet()
        allUris += primaryUri
        val normalizedGenres = genreSpellings.spellingsToStore(genres)
        for (genre in normalizedGenres) {
            dao.insertGenre(GenreEntity(name = genre))
            for (uri in allUris) {
                dao.insertArtistGenre(ArtistGenreEntity(artistUri = uri, genreName = genre))
            }
        }
    }

    /**
     * Fill in genres for the artists that have none, from MusicBrainz.
     *
     * Only the GAPS are walked, not the whole library. MusicBrainz allows one
     * request per second, so on a real history (5574 artists, 539 of them
     * without a genre) working through everything would take hours of radio
     * time, while the gaps take minutes - and the artists that already have
     * genres have them from Music Assistant, which is a better source than a
     * name lookup anyway.
     *
     * An artist whose MBID we know (Music Assistant reports one for most library
     * items) is looked up by id, which is exact; the rest fall back to a name
     * search inside the resolver.
     */
    @Suppress("TooGenericExceptionCaught")
    fun enrichAllUnenriched(serverId: String) {
        scheduleNamesakeRepair()
        if (enrichJob?.isActive == true) {
            // A UI-driven enrichInBackground holds enrichJob, and that path never
            // schedules the discovery sweep. Returning outright here skipped
            // discovery for the WHOLE session whenever a Discover/Library page
            // happened to be enriching when the websocket connected. Discovery
            // owns a separate job and its own guard, so arm it regardless.
            scheduleDiscoveryEnrichment()
            return
        }
        enrichJob = scope.launch {
            try {
                syncLibraryArtistsWhenDue(serverId)
                revalidateNameResolvedIdentities()
                val allGaps = dao.getArtistsWithoutGenres()
                // An artist MusicBrainz has already said it does not know is not
                // outstanding work. Without this the enricher re-listed every one
                // of them on each start, reported hundreds to do, then zero done -
                // which reads as a broken engine rather than a settled question.
                // The resolver owns the decision so the cache-key format stays in
                // one place.
                // Keyed by name AND id: the same artist legitimately appears under
                // several uris, so two gap rows can share a name, and keying on the
                // name alone silently kept only the last of them.
                val byRef = allGaps.associateBy { MusicBrainzGenreResolver.ArtistRef(it.name, it.mbid, it.sampleTrack) }
                val gaps = musicBrainzGenreResolver
                    .stillWorthAsking(byRef.keys)
                    .mapNotNull { byRef[it] }
                if (gaps.isEmpty()) {
                    // The library being settled is the NORMAL steady state, not a
                    // reason to stop: the discovery pool is where the work is once
                    // it is. Returning here left the enricher idle for good.
                    Log.d(TAG, "No artists left to enrich (${allGaps.size} already answered)")
                    scheduleDiscoveryEnrichment()
                    return@launch
                }
                Log.d(TAG, "Enriching ${gaps.size} artists (${allGaps.size - gaps.size} already answered)")
                _progress.value = EnrichmentProgress(total = gaps.size, isRunning = true)
                var enriched = 0
                var processed = 0
                val tally = OutcomeTally()
                for (gap in gaps) {
                    try {
                        val answer = musicBrainzGenreResolver
                            .resolveDetailed(gap.name, gap.mbid, gap.sampleTrack)
                        tally.add(answer.outcome)
                        if (answer.genres.isNotEmpty()) {
                            writeArtistGenres(gap.name, answer.genres)
                            enriched++
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to enrich ${gap.name}: ${e.message}")
                    }
                    processed++
                    _progress.value = _progress.value.copy(processed = processed, enriched = enriched)
                }
                Log.d(TAG, "Genre enrichment done: $enriched/${gaps.size} enriched (${tally.describe()})")
                _progress.value = EnrichmentProgress(
                    total = gaps.size, processed = processed, enriched = enriched, isRunning = false
                )
                scheduleDiscoveryEnrichment()
            } catch (e: Exception) {
                Log.e(TAG, "Genre enrichment failed", e)
                _progress.value = _progress.value.copy(isRunning = false)
            }
        }
    }

    /**
     * Second phase: the discovery artists the Smart Mix genre gate cannot judge.
     *
     * The library gaps above are a finite, shrinking set - on a real library the
     * enricher settles into "No artists left to enrich" and then sits idle while
     * the mix still has thousands of unjudgeable candidates. Those candidates are
     * artists the user has never played, so the library sweep never sees them and
     * only the similar-artist cache knows their names.
     *
     * The Smart Mix build used to warm these itself, twenty per run, which does
     * not work: the seed warm resolved 0 of 20 on thirteen consecutive builds in
     * 10 ms - every slot spent on artists MusicBrainz had already answered
     * "nothing" for, because the cache hides empty answers and they resurface as
     * gaps forever. Here [MusicBrainzGenreResolver.stillWorthAsking] settles that
     * question once, and the work runs outside the build so no mix ever waits.
     *
     * Runs until the queue is empty, like the library sweep above. It used to
     * stop after a fixed 300, which meant an app left open all day did nothing
     * more after the first twenty minutes and the backlog only moved when the
     * websocket reconnected. Termination is guaranteed by
     * [MusicBrainzGenreResolver.stillWorthAsking]: every artist asked is cached,
     * empty answer included, so it cannot come back in a later round.
     */
    /**
     * One-off re-check of artists whose MusicBrainz identity was decided by a bare
     * name, now that a recording can decide it properly.
     *
     * A name is not an identity. Searching "Labelle" returns the American soul group
     * "LaBelle" at score 100 and the exact "Labelle" - the Reunion Island electronic
     * producer actually in the library - at 86, so the top hit was the wrong artist
     * and no score threshold could have caught it. Those genres then became the
     * envelope of a whole Smart Mix, which filled with French chanson.
     *
     * Cached answers live for 90 days, so the improved lookup alone would not reach
     * the ones already stored (1727 of them on a real library). This clears exactly
     * those rows - name-keyed AND backed by a recording we hold - so the enricher
     * re-asks them through the recording path. Their `artist_genres` go too, because
     * the write is insert-ignore: keeping them would merge the old wrong tags with
     * the new right ones and describe the artist as both.
     *
     * Guarded by a revision flag so it runs once per bump, not on every connect.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun revalidateNameResolvedIdentities() {
        try {
            if (settingsRepository.musicBrainzIdentityRevision.first() >= MB_IDENTITY_REVISION) return
            val stale = dao.getNameResolvedArtistsWithRecording()
            if (stale.isEmpty()) {
                settingsRepository.setMusicBrainzIdentityRevision(MB_IDENTITY_REVISION)
                return
            }
            stale.chunked(DELETE_CHUNK).forEach { chunk ->
                transactions.inTransaction {
                    dao.deleteMusicBrainzTags(chunk)
                    dao.deleteArtistGenresByNames(chunk)
                }
            }
            settingsRepository.setMusicBrainzIdentityRevision(MB_IDENTITY_REVISION)
            Log.d(TAG, "Identity re-check: cleared ${stale.size} name-resolved artists for re-lookup")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Identity re-check failed: ${e.message}")
        }
    }

    /**
     * The recording re-check runs first because the repair stores the revision after
     * it; both are no-ops once done, and running the re-check here as well as in the
     * full run only repeats an idempotent delete.
     */
    private fun scheduleNamesakeRepair() {
        if (repairJob?.isActive == true) return
        repairJob = scope.launch {
            revalidateNameResolvedIdentities()
            namesakeGenreRepair.runIfDue()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun scheduleDiscoveryEnrichment() {
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch {
            try {
                enrichDiscoveryArtists()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Discovery enrichment failed", e)
            }
        }
    }

    @VisibleForTesting
    internal suspend fun enrichDiscoveryArtists() {
        // Names already attempted in THIS run. stillWorthAsking normally retires
        // an artist by caching the answer, but a failed cache write would other-
        // wise hand the same name back on the next round forever. This makes
        // progress a property of the loop itself, not of the write succeeding.
        val attempted = mutableSetOf<String>()
        var enriched = 0
        var asked = 0
        val tally = OutcomeTally()
        while (true) {
            val allGaps = try {
                dao.getDiscoveryArtistsWithoutGenres()
            } catch (e: Exception) {
                Log.w(TAG, "Could not list discovery artists: ${e.message}")
                return
            }
            if (allGaps.isEmpty()) break
            val byRef = allGaps.associateBy { MusicBrainzGenreResolver.ArtistRef(it.name, it.mbid) }
            val gaps = musicBrainzGenreResolver.stillWorthAsking(byRef.keys)
                .mapNotNull { byRef[it] }
                .filterNot { it.name in attempted }
            if (gaps.isEmpty()) break
            if (asked == 0) {
                Log.d(TAG, "Enriching discovery artists: ${gaps.size} to ask (${allGaps.size} unjudged in total)")
            }
            for (gap in gaps) {
                attempted += gap.name
                asked++
                try {
                    val answer = musicBrainzGenreResolver
                        .resolveDetailed(gap.name, gap.mbid, gap.sampleTrack)
                    tally.add(answer.outcome)
                    if (answer.genres.isNotEmpty()) {
                        writeDiscoveryArtistGenres(gap, answer.genres)
                        enriched++
                    }
                } catch (e: CancellationException) {
                    // MUST rethrow. Swallowing it here let a cancelled sweep walk
                    // the rest of the queue, failing instantly on every entry and
                    // marking each one `attempted`, which burned the whole backlog
                    // without a single lookup.
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to enrich discovery artist ${gap.name}: ${e.message}")
                }
            }
        }
        if (asked == 0) {
            Log.d(TAG, "No discovery artists left to enrich")
            return
        }
        Log.d(TAG, "Discovery enrichment done: $enriched/$asked enriched (${tally.describe()})")
    }

    /**
     * Genres for an artist that may have no row yet: most discovery candidates
     * have never been played, and `artist_genres` is a foreign key into
     * `artists`, so the row has to exist before the genres can land.
     */
    private suspend fun writeDiscoveryArtistGenres(gap: ArtistNeedingGenres, genres: List<String>) {
        if (gap.uri.isBlank()) return
        // Resolved outside the transaction: the first call reads the database.
        val genreNames = genreSpellings.spellingsToStore(genres)
        // All-or-nothing. These are several independent DAO writes, and a failure
        // part-way leaves the artist holding SOME genres - which is worse than
        // holding none, because both the gap query and stillWorthAsking then treat
        // them as answered and the gate judges them on a truncated tag list
        // forever.
        transactions.inTransaction {
            dao.insertArtist(ArtistEntity(uri = gap.uri, name = gap.name, mbid = gap.mbid))
            val uris = dao.getArtistUrisByName(gap.name).toMutableSet()
            uris += gap.uri
            for (genre in genreNames) {
                dao.insertGenre(GenreEntity(name = genre))
                for (uri in uris) {
                    dao.insertArtistGenre(ArtistGenreEntity(artistUri = uri, genreName = genre))
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    /**
     * [syncLibraryArtists], unless this server's artists were read in the last [LIBRARY_SYNC_WINDOW_MS].
     * A phone reconnects many times a day, and each sync reads the whole library. After a
     * switch to another server it always runs, because the local ids are then checked again.
     */
    private suspend fun syncLibraryArtistsWhenDue(serverId: String) {
        val now = System.currentTimeMillis()
        if (!isDue(settingsRepository.librarySyncedAt(serverId), now, LIBRARY_SYNC_WINDOW_MS)) return
        if (syncLibraryArtists(serverId)) settingsRepository.setLibrarySyncedAt(serverId, now)
    }

    /**
     * Bring the local artist rows in line with the server's library.
     *
     * Music Assistant REUSES library ids: remove an artist and the next one
     * added can take the freed `library://artist/<n>`. Measured against a real
     * server, 113 of 164 library uris pointed at a different artist locally than
     * on the server - `library://artist/41` was stored as Savages while the
     * server had Lindstrøm there.
     *
     * That is not a cosmetic mismatch. Everything downstream keys off the uri:
     * asking for `similar_artists` on artist/41 returns Lindstrøm's neighbours
     * while the mix believes it is expanding a post-punk seed, and the stale
     * genres attached to the uri describe the previous occupant. So a uri whose
     * occupant changed is repointed, its genres are dropped to be rebuilt from
     * MusicBrainz for whoever lives there now, and the previous occupant's plays,
     * feedback and block move off it (see `reassignLibraryArtistUri`).
     *
     * That holds only while the table has one server's ids. Each MA server numbers its own
     * library, and the table has no column that says which server a row came from, so after a
     * switch to another server nearly every id names someone else there. Treating those as
     * reused wiped the plays and feedback of every colliding artist on each switch. Once a
     * second server ([serverId]) has been synced, a reused id is left as it is. A server counts
     * once its listing answered, and it stays counted, so a single sign-in to a test server
     * turns the repoint off for good. That only leaves a stale name behind, and the database
     * per server that replaces this will not need it.
     *
     * The listing comes from whichever server is connected, so the sync stops as soon as that
     * is no longer [serverId]: another server's page would otherwise be read with this one's
     * decision.
     *
     * Returns whether the whole listing was read and stored.
     */
    @VisibleForTesting
    internal suspend fun syncLibraryArtists(serverId: String): Boolean {
        try {
            var repointReused: Boolean? = null
            var offset = 0
            var total = LibraryPageResult()
            while (true) {
                val batch = musicRepository.getArtists(limit = PAGE_SIZE, offset = offset, orderBy = "name")
                if (!connectedTo(serverId)) {
                    Log.d(TAG, "Library sync stopped: the app is no longer connected to the server it started on")
                    return false
                }
                if (batch.isEmpty()) break
                val repoint = repointReused
                    ?: repointsReusedLibraryIds(settingsRepository.addLibrarySyncServer(serverId), serverId)
                        .also { repointReused = it }
                total += transactions.inTransaction { storeLibraryPage(batch, repoint) }
                offset += batch.size
                if (batch.size < PAGE_SIZE) break
            }
            // Only the artists the listing returns are checked for a recycled id. The local
            // table holds many more library uris than the listing mentions (728 against 168
            // on this server), but that gap is not staleness: `library_items` answers with
            // the in-library artists, 166 of those 168 flagged favorite, while we store
            // every artist playback has ever resolved. Confirming the rest cost 60
            // `get_artist` calls on every launch, because the set of already-confirmed uris
            // only lived as long as the process, and across 93k log lines it never once
            // found a reused id.
            if (total.inserted > 0 || total.repointed > 0) {
                Log.d(TAG, "Library sync: ${total.inserted} new, ${total.repointed} uris repointed to a new artist")
            }
            if (total.leftAlone > 0) {
                Log.d(
                    TAG,
                    "Library sync: ${total.leftAlone} ids name another artist here, left alone because " +
                        "the database holds more than one server's ids"
                )
            }
            return offset > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Library artist sync failed: ${e.message}")
            return false
        }
    }

    /** What one page of the listing changed in the local table. */
    private data class LibraryPageResult(val inserted: Int = 0, val repointed: Int = 0, val leftAlone: Int = 0) {
        operator fun plus(other: LibraryPageResult) =
            LibraryPageResult(inserted + other.inserted, repointed + other.repointed, leftAlone + other.leftAlone)
    }

    /** Stores one page of the server's artists. Called inside a transaction, one per page. */
    private suspend fun storeLibraryPage(batch: List<Artist>, repoint: Boolean): LibraryPageResult {
        val artists = batch.filter { it.name.isNotBlank() }
        val known = dao.getArtistsByUris(artists.map { it.uri }).associateBy { it.uri }
        var result = LibraryPageResult()
        for (artist in artists) {
            val local = known[artist.uri]
            if (local == null) {
                // Inserted whether or not the name is already known
                // under some other uri. One artist legitimately has
                // several - `library://artist/59` and
                // `deezer://artist/1201` are the same person - and
                // the library one is the one that matters: it is
                // what resolves provider uris back to the library,
                // and only library items answer `similar_artists`.
                // Skipping it on a name collision left the artist
                // reachable solely through the weaker
                // `similar_tracks` route (measured against a real
                // server: 1 of 167 library artists, Rae & Christian,
                // known locally only as a Deezer uri).
                dao.insertArtist(ArtistEntity(uri = artist.uri, name = artist.name, mbid = artist.mbid))
                result += LibraryPageResult(inserted = 1)
                continue
            }
            when (libraryUriChange(local, artist)) {
                LibraryUriChange.SAME -> Unit
                LibraryUriChange.RENAMED -> dao.replaceArtistIdentity(artist.uri, artist.name, artist.mbid)
                LibraryUriChange.REUSED -> if (repoint) {
                    Log.d(TAG, "Library id reused: ${artist.uri} was '${local.name}', now '${artist.name}'")
                    dao.reassignLibraryArtistUri(artist.uri, local.name, artist.name, artist.mbid)
                    result += LibraryPageResult(repointed = 1)
                } else {
                    result += LibraryPageResult(leftAlone = 1)
                }
            }
        }
        // Fill the id in for artists stored before we read it, and for ones first seen through
        // playback (which has none). Asked for the whole page at once, because nearly every
        // artist has it already and each update searches the table by name.
        val identified = artists.filter { it.mbid != null }
        if (identified.isNotEmpty()) {
            val unidentified = dao.artistNamesWithoutMbid(identified.map { it.name }.distinct()).toSet()
            for (artist in identified) {
                if (artist.name in unidentified) artist.mbid?.let { dao.setArtistMbidIfMissing(artist.name, it) }
            }
        }
        return result
    }

    private fun connectedTo(serverId: String): Boolean =
        (wsClient.connectionState.value as? ConnectionState.Connected)?.serverInfo?.serverId == serverId

    companion object {
        private const val TAG = "GenreEnricher"
        private const val PAGE_SIZE = 500
        private const val LIBRARY_SYNC_WINDOW_MS = 6L * 60 * 60 * 1_000

        /**
         * Bump when a change makes previously cached MusicBrainz identities worth
         * re-asking. 1 = recording-based disambiguation.
         */
        private const val MB_IDENTITY_REVISION = 1

        /** SQLite caps host parameters, so deletes go in chunks. */
        private const val DELETE_CHUNK = 400
    }
}

/**
 * Whether a library id that names another artist on the server is repointed (see
 * `LibraryGenreEnricher.syncLibraryArtists`). Only while every sync so far ran against
 * [current]: with a second server in the table, a different name at the same id is usually the
 * other server's artist, not a reused id.
 */
@VisibleForTesting
internal fun repointsReusedLibraryIds(syncedServers: Set<String>, current: String): Boolean =
    syncedServers == setOf(current)

/** What happened to a library uri between the local row and the server's listing. */
internal enum class LibraryUriChange { SAME, RENAMED, REUSED }

/**
 * Tells a renamed artist apart from a library id that Music Assistant gave to
 * someone else. The difference matters because a reuse moves or drops the
 * previous artist's history (see `PlayHistoryDao.reassignLibraryArtistUri`).
 *
 * The same MusicBrainz id on both sides is the same artist whatever the name
 * says. Otherwise names are compared by [genreKey] (case, accents and
 * punctuation ignored, the rule MA itself uses for aliases), so "Beyonce"
 * becoming "Beyoncé" is a rename and not a new artist.
 */
@VisibleForTesting
internal fun libraryUriChange(local: ArtistIdentityRow, server: Artist): LibraryUriChange = when {
    local.mbid != null && local.mbid == server.mbid ->
        if (local.name == server.name) LibraryUriChange.SAME else LibraryUriChange.RENAMED
    genreKey(local.name) != genreKey(server.name) -> LibraryUriChange.REUSED
    local.name != server.name -> LibraryUriChange.RENAMED
    else -> LibraryUriChange.SAME
}
