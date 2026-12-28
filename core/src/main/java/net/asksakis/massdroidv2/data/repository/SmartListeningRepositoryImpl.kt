package net.asksakis.massdroidv2.data.repository

import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import net.asksakis.massdroidv2.data.database.AlbumEntity
import net.asksakis.massdroidv2.data.database.TransactionRunner
import net.asksakis.massdroidv2.data.database.ArtistFeedbackSignalRow
import net.asksakis.massdroidv2.data.database.ArtistEntity
import net.asksakis.massdroidv2.data.database.BlockedArtistEntity
import net.asksakis.massdroidv2.data.database.PlayHistoryDao
import net.asksakis.massdroidv2.data.database.SmartFeedbackEntity
import net.asksakis.massdroidv2.data.database.SUPPRESSED_ARTIST_SEPARATOR
import net.asksakis.massdroidv2.data.database.PlayOrigin
import net.asksakis.massdroidv2.data.database.TrackArtistEntity
import net.asksakis.massdroidv2.data.database.TrackEntity
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.ArtistLearningMetrics
import net.asksakis.massdroidv2.domain.repository.ArtistAliasLookup
import net.asksakis.massdroidv2.domain.repository.ArtistAliasResolver
import net.asksakis.massdroidv2.domain.repository.BlockedArtistInfo
import net.asksakis.massdroidv2.domain.repository.DislikeReceipt
import net.asksakis.massdroidv2.domain.repository.MixExcludedTracks
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import net.asksakis.massdroidv2.domain.repository.aliasesOrEmpty
import net.asksakis.massdroidv2.domain.recommendation.FULL_LISTEN_RATIO
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.domain.recommendation.genreKey
import net.asksakis.massdroidv2.domain.recommendation.MIX_EXCLUSION_SCORE
import net.asksakis.massdroidv2.domain.recommendation.MIX_SKIP_EXCLUSION_DAYS
import net.asksakis.massdroidv2.domain.recommendation.addTrackSignal
import net.asksakis.massdroidv2.domain.recommendation.effectiveTrackScore
import net.asksakis.massdroidv2.domain.recommendation.isTrackExcludedFromMixes
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp

@Singleton
class SmartListeningRepositoryImpl @Inject constructor(
    private val dao: PlayHistoryDao,
    private val settingsRepository: SettingsRepository,
    private val transactions: TransactionRunner,
    private val artistAliases: ArtistAliasResolver
) : SmartListeningRepository {

    companion object {
        private const val TAG = "SmartListeningRepo"
        private const val MILLIS_PER_DAY = 86_400_000L
        private const val DECAY_DAYS = 60.0

        private const val SKIP_ARTIST_SIGNAL = -0.50
        private const val SKIP_ARTIST_DAMPENING = 0.25
        /** The [scaleSkipSignal] tier for leaving between a quarter and half of the track. */
        private const val HALF_TRACK_SKIP_SIGNAL = -0.20

        /**
         * The stored skip signal at or below which a skip keeps a track out of mixes:
         * the listener left before half of the track. smart_feedback stores the
         * artist-dampened value, so the tier is dampened the same way. A skip at half
         * of the track or later (-0.08, -0.03) does not exclude it.
         */
        internal const val REAL_SKIP_STORED_SIGNAL = HALF_TRACK_SKIP_SIGNAL * SKIP_ARTIST_DAMPENING
        /** Below this a skip reads as outright rejection. */
        private const val HARD_SKIP_SEC = 15.0
        /** Below this it still reads as dislike, just a milder one. */
        private const val SOFT_SKIP_SEC = 30.0
        private const val LISTEN_ARTIST_SIGNAL = 0.20
        private const val LIKE_ARTIST_SIGNAL = 0.60
        private const val UNLIKE_ARTIST_SIGNAL = -0.70

        /**
         * Where an explicitly disliked track's score is set. It no longer does the
         * suppressing: the `disliked_at` mark does that, permanently, while this
         * score fades like any other. The value stays as the marker the undo
         * compares against, and so that a track whose mark is lifted starts from
         * a clear negative.
         */
        private const val DISLIKE_TRACK_SCORE = -2.0

        /** The top tier of [scaleListenSignal]: a listen past ~75% of the track. */
        private const val FULL_LISTEN_SIGNAL = 0.28
        private const val GENERATED_FULL_LISTEN_SCALE = 0.5

        /**
         * The stored signals of a full listen (the top tier of [scaleListenSignal]):
         * organic, and from a Smart Mix or Genre Radio, which stores it at
         * [GENERATED_FULL_LISTEN_SCALE]. A full listen after a real skip brings the
         * track back into mixes. The 50 to 75% tier of an organic listen stores 0.18,
         * above the mix value, so the two values are matched exactly instead of with
         * a threshold.
         */
        internal val FULL_LISTEN_STORED_SIGNALS = listOf(
            FULL_LISTEN_SIGNAL,
            FULL_LISTEN_SIGNAL * GENERATED_FULL_LISTEN_SCALE
        )
        private const val GENERATED_PARTIAL_LISTEN_SCALE = 0.15

        private const val SUPPRESS_SCORE_THRESHOLD = -1.5
        private const val SUPPRESS_NEGATIVE_MIN = 3
    }

    override val blockedArtistUris: Flow<Set<String>> =
        dao.observeBlockedArtistUris().map { it.toSet() }

    override suspend fun recordSkip(track: Track, artists: List<Pair<String, String>>, listenedMs: Long?) {
        if (!settingsRepository.smartListeningEnabled.first()) return
        val trackSignal = scaleSkipSignal(listenedMs, track.duration)
        val artistSignal = trackSignal * SKIP_ARTIST_DAMPENING
        insertArtistSignals(
            track = track,
            artists = artists,
            action = "skip",
            signalPerArtist = artistSignal,
            trackSignalOverride = trackSignal,
            listenedMs = listenedMs
        )
    }

    override suspend fun recordListen(
        track: Track,
        artists: List<Pair<String, String>>,
        listenedMs: Long?,
        origin: PlayOrigin
    ) {
        if (!settingsRepository.smartListeningEnabled.first()) return
        val base = scaleListenSignal(listenedMs, track.duration)
        val signal = base * generatedListenScale(origin, base)
        insertArtistSignals(
            track = track,
            artists = artists,
            action = "listen",
            signalPerArtist = signal,
            listenedMs = listenedMs
        )
    }

    /**
     * How much a listen from [origin] is worth, relative to an organic one.
     *
     * A mix serving a track and the listener not skipping it is EXPOSURE, not
     * choice, and treating it as full preference is how the engine came to feed on
     * itself: Metaform reached a track score of +1.2 without the listener ever
     * choosing him, purely from passive full listens of mix-served tracks, and then
     * anchored a hip hop mix for someone who never plays hip hop.
     *
     * The rules follow the improvement plan's source-aware policy:
     * - a NEGATIVE signal (early bail) keeps full strength regardless of origin,
     *   because rejecting what the mix chose is real information about the mix;
     * - a positive signal from a generated queue is scaled down: a full listen to
     *   [GENERATED_FULL_LISTEN_SCALE] (moderate evidence: they let it play out),
     *   a partial one to [GENERATED_PARTIAL_LISTEN_SCALE] (barely evidence);
     * - organic and unknown keep full strength. Unknown is deliberately NOT
     *   discounted: most of it is the listener's own queue resumed after a process
     *   restart, and discounting it would neuter the signal that drives everything.
     */
    @VisibleForTesting
    internal fun generatedListenScale(origin: PlayOrigin, signal: Double): Double = when {
        signal <= 0.0 -> 1.0
        !origin.generated -> 1.0
        signal >= FULL_LISTEN_SIGNAL -> GENERATED_FULL_LISTEN_SCALE
        else -> GENERATED_PARTIAL_LISTEN_SCALE
    }

    override suspend fun recordLike(track: Track, artists: List<Pair<String, String>>) {
        if (!settingsRepository.smartListeningEnabled.first()) return
        insertArtistSignals(
            track = track,
            artists = artists,
            action = "like",
            signalPerArtist = LIKE_ARTIST_SIGNAL
        )
    }

    override suspend fun recordUnlike(track: Track, artists: List<Pair<String, String>>) {
        if (!settingsRepository.smartListeningEnabled.first()) return
        insertArtistSignals(
            track = track,
            artists = artists,
            action = "unlike",
            signalPerArtist = UNLIKE_ARTIST_SIGNAL
        )
    }

    override suspend fun recordDislike(
        track: Track,
        artists: List<Pair<String, String>>
    ): DislikeReceipt? {
        if (!settingsRepository.smartListeningEnabled.first()) return null
        val trackKey = MediaIdentity.canonicalTrackKey(track.itemId, track.uri) ?: return null
        val normalized = normalizeArtists(track, artists)
        if (normalized.isEmpty()) return null

        val now = System.currentTimeMillis()
        // The artist is only brushed, using the same dampening a skip gets: one
        // bad track is not a verdict on whoever made it. Rejecting the artist
        // outright is what the block list is for.
        val artistSignal = UNLIKE_ARTIST_SIGNAL * SKIP_ARTIST_DAMPENING
        // One transaction: a dislike that filed its feedback but failed to bury
        // the track would leave it playable with a negative mark against it.
        // The score is read in here too, so two dislikes of the same track
        // cannot both snapshot the same starting value and hand out receipts
        // that undo to the wrong place. The receipt keeps the FADED score at
        // this moment; the undo restores it stamped with this same time, so the
        // score goes on fading as if the dislike had never happened.
        val previousScore = transactions.inTransaction {
            val before = dao.getTrackScoreState(trackKey)
                ?.let { effectiveTrackScore(it.score, it.scoreUpdatedAt, now) }
                ?: 0.0
            insertArtistSignals(
                track = track,
                artists = artists,
                action = "dislike",
                signalPerArtist = artistSignal,
                trackSignalOverride = 0.0,
                now = now
            )
            // Set, not adjust, and marked: the mark keeps the track out of mixes
            // whatever it scored before and however long ago this was.
            dao.setTrackScore(trackKey, DISLIKE_TRACK_SCORE, dislikedAt = now)
            before
        }
        Log.d(TAG, "Disliked $trackKey (score $previousScore -> $DISLIKE_TRACK_SCORE)")
        return DislikeReceipt(
            trackKey = trackKey,
            previousScore = previousScore,
            artistSignal = artistSignal,
            artistUris = normalized.map { it.first },
            createdAt = now,
        )
    }

    override suspend fun undoDislike(receipt: DislikeReceipt) {
        val restored = transactions.inTransaction {
            // Compare-and-set, not a blind write: if anything has scored this
            // track since the dislike, that opinion is newer than the undo and
            // keeps precedence. The mark and the feedback row go either way,
            // since the listener did take the dislike back; the mark only if it
            // is this dislike's, so an older undo cannot lift a newer dislike.
            val changed = dao.restoreTrackScoreIfUnchanged(
                trackUri = receipt.trackKey,
                expected = DISLIKE_TRACK_SCORE,
                dislikedAt = receipt.createdAt,
                restore = receipt.previousScore,
            )
            dao.clearTrackDislike(receipt.trackKey, receipt.createdAt)
            dao.deleteSmartFeedback(receipt.trackKey, "dislike", receipt.createdAt)
            changed > 0
        }
        Log.d(
            TAG,
            if (restored) "Undid dislike for ${receipt.trackKey} (score back to ${receipt.previousScore})"
            else "Undid dislike for ${receipt.trackKey}; score left alone, something scored it since"
        )
    }

    /**
     * Blocks or unblocks an artist under EVERY uri the server knows for them.
     *
     * One artist reaches the app under several uris - the library row and one
     * per provider carrying them - and which one a screen hands over depends on
     * where the artist was found. Storing only that one meant a block placed
     * from the library never matched the same artist arriving from a queue
     * event, so the "blocked" artist kept playing (reported for The Midnight:
     * blocked as `library://artist/202`, playing as a Deezer uri).
     *
     * Aliases come from Music Assistant, so this stays provider-agnostic. If the
     * server cannot be reached the caller's own uri is still stored, which is no
     * worse than the previous behaviour.
     */
    override suspend fun setArtistBlocked(artistUri: String, artistName: String?, blocked: Boolean) {
        val artistKey = MediaIdentity.canonicalArtistKey(uri = artistUri) ?: return
        val name = artistName?.takeIf { it.isNotBlank() }
        val keys = (listOf(artistKey) + artistAliases.lookup(artistKey).aliasesOrEmpty())
            .mapNotNull { MediaIdentity.canonicalArtistKey(uri = it) }
            .distinct()
        if (blocked) {
            val now = System.currentTimeMillis()
            dao.upsertBlockedArtists(
                keys.map { BlockedArtistEntity(artistUri = it, artistName = name, blockedAt = now) }
            )
            Log.d(TAG, "Blocked artist ${name ?: artistKey} under ${keys.size} uri(s): $keys")
        } else {
            for (key in keys) dao.deleteBlockedArtist(key)
            // Aliases are resolved from the server, so an unblock made offline
            // would leave the other uris blocked and the artist still silenced
            // with no way to tell why. Clearing by name as well is the forgiving
            // direction: the worst case is releasing a same-named artist the
            // listener also blocked, rather than a block that cannot be undone.
            name?.let { dao.deleteBlockedArtistsByName(it) }
            Log.d(TAG, "Unblocked artist ${name ?: artistKey}")
        }
    }

    override suspend fun backfillBlockedArtistAliases(providersFingerprint: String): Boolean {
        // An empty fingerprint means the provider list has not been read yet.
        // Expanding now would record "expanded against nothing" and then never
        // run again, which is worse than waiting for the next connect.
        if (providersFingerprint.isBlank()) return false
        if (settingsRepository.blockedArtistAliasProviders.first() == providersFingerprint) return false
        val existing = dao.getBlockedArtists()
        if (existing.isEmpty()) {
            settingsRepository.setBlockedArtistAliasProviders(providersFingerprint)
            return false
        }
        val blockedUris = existing.mapTo(HashSet()) { it.artistUri }
        var added = 0
        for (row in existing) {
            val lookup = artistAliases.lookup(row.artistUri)
            if (lookup is ArtistAliasLookup.Failed) {
                // Recording the providers now would mark this expansion done with
                // the rest of the blocks unexpanded, and it would not run again
                // until the providers change. A lost connection made every lookup
                // after it fail the same way.
                Log.w(TAG, "Blocked-artist expansion stopped at ${row.artistUri}, +$added uri(s); retried on the next connect")
                return added > 0
            }
            // A library uri names whatever artist has that id on the server connected now. The
            // local database outlives a switch to another server, where the same id is usually
            // another artist; blocking its uris would block that artist under this one's name.
            // So a server's own uri counts only when the server names the same artist. Provider
            // uris name the same item on every server and are expanded as before.
            if (lookup is ArtistAliasLookup.Resolved && isServerLocalUri(row.artistUri) &&
                !isSameArtist(row.artistName, lookup.artistName)
            ) {
                Log.d(TAG, "Blocked-artist expansion skipped ${row.artistUri}: '${row.artistName}' is '${lookup.artistName}' here")
                continue
            }
            val aliases = lookup.aliasesOrEmpty()
                .mapNotNull { MediaIdentity.canonicalArtistKey(uri = it) }
                .filter { it != row.artistUri }
            if (aliases.isEmpty()) continue
            dao.upsertBlockedArtists(
                aliases.map {
                    BlockedArtistEntity(
                        artistUri = it,
                        artistName = row.artistName,
                        blockedAt = row.blockedAt
                    )
                }
            )
            // Rows already blocked are written again, which names an unnamed one,
            // but only new uris are counted.
            added += aliases.count { blockedUris.add(it) }
        }
        settingsRepository.setBlockedArtistAliasProviders(providersFingerprint)
        Log.d(TAG, "Blocked-artist expansion for [$providersFingerprint]: ${existing.size} blocks, +$added uri(s)")
        return added > 0
    }

    override suspend fun getBlockedArtistUris(): Set<String> = dao.getBlockedArtistUris().toSet()

    override suspend fun clearBlockedArtists() {
        dao.clearBlockedArtists()
        Log.w(TAG, "Blocked artists cleared by user action")
    }

    override suspend fun getBlockedArtists(): List<BlockedArtistInfo> =
        (dao.getBlockedArtistsForDisplay() + dao.getUnnamedBlockedArtists())
            .sortedByDescending { it.blockedAt }
            .map {
                BlockedArtistInfo(
                    artistUri = it.artistUri,
                    artistName = it.artistName,
                    blockedAt = it.blockedAt
                )
            }

    override suspend fun getArtistMetrics(days: Int): Map<String, ArtistLearningMetrics> {
        val since = System.currentTimeMillis() - days * MILLIS_PER_DAY
        val rows = dao.getArtistFeedbackSignals(since)
        return computeArtistMetrics(rows)
    }

    override suspend fun getSuppressedArtistUris(days: Int): Set<String> {
        return getArtistMetrics(days)
            .filter { (_, m) ->
                m.score <= SUPPRESS_SCORE_THRESHOLD && m.negativeSignals >= SUPPRESS_NEGATIVE_MIN
            }
            .keys
    }

    /**
     * The tracks kept out of generated mixes ([isTrackExcludedFromMixes]). The
     * decision happens here, not in SQL: it depends on the faded score, which a
     * query cannot compute. The DAO narrows the rows with an exact prefilter:
     * fading only moves a score toward zero, so a stored score at or above
     * [MIX_EXCLUSION_SCORE] can never fade below it.
     *
     * A disliked track gets one key per credited artist: the mix side keys a
     * candidate by its lead artist, which the database cannot tell apart from the
     * others, so each of them has to be able to match. A track that is out for its
     * score or a skip gets a key only when it credits one artist, so a skipped "Zed
     * feat. Alma" does not also keep a different "Alma" song with the same title out.
     * Such a track with several credits is matched by its uri.
     */
    override suspend fun getMixExcludedTracks(): MixExcludedTracks {
        val now = System.currentTimeMillis()
        val skippedSince = now - MIX_SKIP_EXCLUSION_DAYS * MILLIS_PER_DAY
        val uris = mutableSetOf<String>()
        val keys = mutableSetOf<String>()
        val candidates = dao.getSuppressionCandidates(
            MIX_EXCLUSION_SCORE, skippedSince, REAL_SKIP_STORED_SIGNAL, FULL_LISTEN_STORED_SIGNALS
        )
        for (row in candidates) {
            val effective = effectiveTrackScore(row.score, row.scoreUpdatedAt, now)
            val excluded = isTrackExcludedFromMixes(
                effective = effective,
                dislikedAt = row.dislikedAt,
                lastSkippedAt = row.lastSkippedAt,
                lastPositiveAt = row.lastPositiveAt,
                now = now
            )
            if (!excluded) continue
            uris += row.uri
            val artistNames = row.artistNames.orEmpty().split(SUPPRESSED_ARTIST_SEPARATOR).filter { it.isNotBlank() }
            if (row.dislikedAt == null && artistNames.size != 1) continue
            artistNames.mapNotNullTo(keys) { name -> trackIdentityKey(name, row.trackName).takeIf { it.isNotBlank() } }
        }
        return MixExcludedTracks(uris, keys)
    }

    @VisibleForTesting
    internal fun scaleSkipSignal(listenedMs: Long?, durationSec: Double?): Double {
        if (listenedMs == null || durationSec == null || durationSec <= 0.0) return SKIP_ARTIST_SIGNAL
        val listenedSec = listenedMs / 1000.0
        val ratio = listenedSec / durationSec
        return when {
            // A skip inside the first quarter-minute is a judgement about the
            // track; the boundaries used to sit at 5s and 15s, which asked the
            // listener to react faster than anyone reasonably does. Measured on
            // a real history: 15% of skips landed under 5s and were dominated by
            // navigation rather than dislike (the `previous` button used to file
            // one of these too, and that is where the noise came from).
            listenedSec < HARD_SKIP_SEC -> -0.60
            listenedSec < SOFT_SKIP_SEC -> -0.45
            ratio < 0.25 -> -0.35
            ratio < 0.50 -> HALF_TRACK_SKIP_SIGNAL
            ratio < 0.75 -> -0.08
            else -> -0.03
        }
    }

    @VisibleForTesting
    internal fun scaleListenSignal(listenedMs: Long?, durationSec: Double?): Double {
        if (listenedMs == null || durationSec == null || durationSec <= 0.0) return LISTEN_ARTIST_SIGNAL
        val ratio = (listenedMs / 1000.0 / durationSec).coerceIn(0.0, 1.0)
        return when {
            ratio < 0.15 -> -0.20
            ratio < 0.30 -> -0.05
            ratio < 0.50 -> 0.08
            ratio < FULL_LISTEN_RATIO -> 0.18
            else -> FULL_LISTEN_SIGNAL
        }
    }

    private suspend fun insertArtistSignals(
        track: Track,
        artists: List<Pair<String, String>>,
        action: String,
        signalPerArtist: Double,
        trackSignalOverride: Double? = null,
        listenedMs: Long? = null,
        // Passed in when the caller needs the rows to carry a timestamp it can
        // find again, which is how a dislike is undone.
        now: Long = System.currentTimeMillis()
    ) {
        val trackKey = MediaIdentity.canonicalTrackKey(track.itemId, track.uri) ?: return
        val albumKey = MediaIdentity.canonicalAlbumKey(track.albumItemId, track.albumUri)
        val normalized = normalizeArtists(track, artists)
        if (normalized.isEmpty()) return

        val feedback = normalized.map { (artistUri, _) ->
            SmartFeedbackEntity(
                trackUri = trackKey,
                artistUri = artistUri,
                action = action,
                signal = signalPerArtist,
                createdAt = now
            )
        }
        val trackScore = trackSignalOverride ?: signalPerArtist
        transactions.inTransaction {
            if (!albumKey.isNullOrBlank()) {
                dao.insertAlbum(
                    AlbumEntity(
                        uri = albumKey,
                        name = track.albumName,
                        imageUrl = track.imageUrl,
                        year = sanitizeYear(track.year)
                    )
                )
            }
            dao.insertTrack(
                TrackEntity(
                    uri = trackKey,
                    name = track.name,
                    albumUri = albumKey,
                    duration = track.duration,
                    imageUrl = track.imageUrl
                )
            )
            normalized.forEach { (artistUri, artistName) ->
                dao.insertArtist(ArtistEntity(uri = artistUri, name = artistName.ifBlank { "Artist" }))
                // Link the two as well, not just store them side by side. Without
                // this a track first seen through feedback had a row in `tracks` and
                // a row in `artists` but nothing joining them, so nothing could name
                // its artist afterwards: measured on a real library, 15 of 22
                // disliked tracks had no artist link, which is exactly the set a
                // recording-level rejection cannot recognise elsewhere.
                dao.insertTrackArtist(TrackArtistEntity(trackUri = trackKey, artistUri = artistUri))
            }
            dao.insertSmartFeedback(feedback)
            // A zero delta is not a score change. The dislike path passes one
            // because it sets the score absolutely instead, and issuing the
            // no-op write anyway just puts a second, contradictory-looking
            // statement about the same track in the same transaction.
            if (trackScore != 0.0) applyTrackSignal(trackKey, trackScore, now)
        }
        val artistNames = normalized.joinToString(", ") { it.second }
        val label = when {
            action == "skip" && signalPerArtist <= -0.45 -> "HARD SKIP"
            action == "skip" -> "SOFT SKIP"
            action == "listen" && signalPerArtist >= 0.18 -> "FULL LISTEN"
            action == "listen" && signalPerArtist > 0.0 -> "PARTIAL LISTEN"
            action == "listen" -> "LOW LISTEN"
            action == "like" -> "LIKE"
            action == "unlike" -> "UNLIKE"
            else -> action.uppercase(Locale.US)
        }
        val listenInfo = if (listenedMs != null && track.duration != null && track.duration > 0) {
            val listenedSec = listenedMs / 1000
            val durationSec = track.duration.toInt()
            val pct = ((listenedMs / 1000.0 / track.duration) * 100).toInt().coerceAtMost(100)
            " | ${listenedSec}s/${durationSec}s ($pct%)"
        } else {
            ""
        }
        Log.d(
            TAG,
            "[$label] \"${track.name}\" by $artistNames | signal=${String.format(Locale.US, "%+.2f", signalPerArtist)}$listenInfo"
        )
    }

    /**
     * Read, fade, add, write. Runs inside the caller's transaction so a second
     * signal for the same track cannot read the value this one is about to
     * replace. The row exists because the caller has just inserted it.
     */
    private suspend fun applyTrackSignal(trackKey: String, delta: Double, now: Long) {
        val state = dao.getTrackScoreState(trackKey)
        val updated = addTrackSignal(
            stored = state?.score ?: 0.0,
            updatedAt = state?.scoreUpdatedAt ?: now,
            delta = delta,
            now = now
        )
        dao.updateTrackScore(trackKey, updated, updatedAt = now)
    }

    private fun normalizeArtists(
        track: Track,
        artists: List<Pair<String, String>>
    ): List<Pair<String, String>> {
        val normalized = artists.mapNotNull { (uri, name) ->
            MediaIdentity.canonicalArtistKey(uri = uri)?.let { it to name }
        }.distinctBy { it.first }
        if (normalized.isNotEmpty()) return normalized
        val primaryUri = MediaIdentity.canonicalArtistKey(track.artistItemId, track.artistUri) ?: return emptyList()
        val primaryName = track.artistNames
            .split(",")
            .firstOrNull()
            ?.trim()
            .orEmpty()
            .ifBlank { "Artist" }
        return listOf(primaryUri to primaryName)
    }

    private fun sanitizeYear(year: Int?): Int? = year?.takeIf { it > 0 }

    private fun computeArtistMetrics(rows: List<ArtistFeedbackSignalRow>): Map<String, ArtistLearningMetrics> {
        val now = System.currentTimeMillis()
        val grouped = rows.groupBy { it.artistName }
        return grouped.entries.associate { (_, signals) ->
            val canonicalUri = signals.minOf { it.artistUri }
            val score = signals.sumOf { row ->
                val ageDays = ((now - row.createdAt).coerceAtLeast(0L)).toDouble() / MILLIS_PER_DAY
                val decay = exp(-ageDays / DECAY_DAYS)
                row.signal * decay
            }
            val negativeSignals = signals.count { it.signal < 0.0 }
            canonicalUri to ArtistLearningMetrics(
                score = score,
                negativeSignals = negativeSignals,
                totalSignals = signals.size
            )
        }
    }
}

/**
 * Whether a blocked artist's stored name and the name the server gives are the same artist,
 * compared by [genreKey] (case, accents and punctuation ignored), as the library sync tells a
 * reused library id from a rename. A missing name on either side is not the same artist.
 */
internal fun isSameArtist(blockedName: String?, serverName: String?): Boolean {
    if (blockedName.isNullOrBlank() || serverName.isNullOrBlank()) return false
    return genreKey(blockedName) == genreKey(serverName)
}
