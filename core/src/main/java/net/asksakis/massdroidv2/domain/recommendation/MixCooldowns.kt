package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.util.tryOrElse

private const val TAG = "MixOrchestrator"

// How many recent mixes' tracks feed the cross-mix cool-down. Raised 3 -> 12
// after offline tuning: at depth 3 a track fell out of the cool-down after only
// 3 mixes and cycled straight back, so >50% of each mix was already-heard
// tracks. Depth 12 (with the stronger SeedTrack penalties) roughly halves that.
private const val SMART_MIX_HISTORY_DEPTH = 12

// Raised 4 -> 8 on 2026-11-20. A small genre family comes back after five to
// eight mixes, and at depth 4 its artists were free again by then: two darkwave
// mixes eight mixes apart shared 22 of 40 artists.
private const val RECENT_ARTIST_HISTORY_DEPTH = 8
private const val RECENT_GENRE_EXCLUSION_DEPTH = 3

// Seed-track clusters rotate deeper than the genre engine's picked genre: the
// seed pool now spans ~37 distinct anchor genres on a real library, so keeping
// six mixes of history spreads consecutive mixes across it instead of cycling
// three clusters. Falls back gracefully (the generator drops to the full window
// when nothing outside the history is left), so a thin library is unaffected.
// The whole window drives the exact-genre rotation; a family hop avoids only the
// families of the newest two clusters (HOP_FAMILY_AVOID_DEPTH in the generator).
private const val SEED_CLUSTER_ROTATION_DEPTH = 6

/** The cooldown a delivered mix consumes: exactly what the server accepted. */
internal data class MixCooldown(
    val trackUris: Set<String>,
    val artistKeys: Set<String>
)

/**
 * Which of [tracks] a mix consumes, given what the queue accepted.
 *
 * Pure and separate from the commit itself so the rule can be pinned by a test:
 * the bug this replaces was ordering (cooldowns written before delivery), and the
 * rule that has to hold afterwards is that a rejected track costs nothing. An
 * artist survives in the cooldown only if at least one of THEIR tracks was
 * accepted, which is why the keys are derived from the accepted tracks rather than
 * from the whole mix.
 */
internal fun cooldownFor(tracks: List<Track>, result: QueueLoadResultView): MixCooldown {
    val accepted = result.acceptedUris.toSet()
    if (accepted.isEmpty()) return MixCooldown(emptySet(), emptySet())
    val acceptedTracks = tracks.filter { it.uri in accepted }
    val artistKeys = acceptedTracks.flatMapTo(mutableSetOf()) { trackArtistCooldownKeys(it) }
    return MixCooldown(acceptedTracks.mapTo(mutableSetOf()) { it.uri }, artistKeys)
}

/**
 * What the recent mixes played, so the next one plays something else. The windows are stored,
 * because Android ends a backgrounded app routinely. Changed only by the holder of the
 * orchestrator's build mutex.
 */
@Singleton
class MixCooldowns @Inject constructor(
    private val settingsRepository: SettingsRepository,
) {
    // ---- Recent-mix cool-down history (shared across taps for variety) ----
    private val recentSmartMixHistory: ArrayDeque<Set<String>> = ArrayDeque()
    private val recentSmartMixArtists: ArrayDeque<Set<String>> = ArrayDeque()
    private val recentSmartMixGenres: ArrayDeque<String> = ArrayDeque()

    // Cluster genres of the last few SEED-TRACK smart mixes, oldest first: the
    // generator's primary-seed pick avoids their exact genres, and a family hop
    // avoids the families of the newest ones, so consecutive mixes rotate.
    private val recentSeedClusterGenres: ArrayDeque<Set<String>> = ArrayDeque()

    // The cluster rotation is the one cool-down that must outlive the process:
    // Android kills a backgrounded app routinely, and an empty window let the next
    // mix rebuild the cluster the previous one just used. Hydrated lazily on first
    // use rather than in init{}, so a FAB tap cannot race the load and read empty.
    private var clusterRotationHydrated = false

    /**
     * The track/artist/genre cool-down windows are persisted for the same reason the
     * cluster rotation is. They used to live only in memory, so a process death
     * (routine on Android for a backgrounded app) reset almost all of the cross-mix
     * repetition protection and the next mix could rebuild what the last one served.
     * Hydrated lazily on first use, never in init{}, so a FAB tap cannot race the
     * load and read empty.
     */
    private var cooldownHydrated = false

    /** The tracks of the recent mixes. */
    val trackUris: Set<String> get() = recentSmartMixHistory.flatten().toSet()

    /** The artist keys of each recent mix, oldest first. */
    val artistWindows: List<Set<String>> get() = recentSmartMixArtists.toList()

    /** The genres the genre engine picked for the recent mixes, oldest first. */
    val genres: List<String> get() = recentSmartMixGenres.toList()

    /** The seed clusters of the recent mixes, oldest first. */
    val clusters: List<Set<String>> get() = recentSeedClusterGenres.toList()

    /**
     * Loads the persisted recent-mix windows once per process.
     *
     * Only fills what this process has not already recorded itself, so a mix built
     * before the hydration cannot be overwritten by an older stored window. A
     * failure here costs variety, never the mix.
     */
    suspend fun hydrateCooldowns() {
        if (cooldownHydrated) return
        cooldownHydrated = true
        tryOrElse({ e -> Log.w(TAG, "cooldown hydrate failed: ${e.message}") }) {
            if (recentSmartMixHistory.isEmpty()) {
                settingsRepository.recentMixTrackUris.first()
                    .takeLast(SMART_MIX_HISTORY_DEPTH)
                    .forEach { recentSmartMixHistory.addLast(it) }
            }
            if (recentSmartMixArtists.isEmpty()) {
                settingsRepository.recentMixArtistKeys.first()
                    .takeLast(RECENT_ARTIST_HISTORY_DEPTH)
                    .forEach { recentSmartMixArtists.addLast(it) }
            }
            if (recentSmartMixGenres.isEmpty()) {
                settingsRepository.recentMixGenres.first()
                    .takeLast(RECENT_GENRE_EXCLUSION_DEPTH)
                    .forEach { recentSmartMixGenres.addLast(it) }
            }
            Log.d(
                TAG,
                "cooldown: hydrated ${recentSmartMixHistory.size} track windows, " +
                    "${recentSmartMixArtists.size} artist windows, " +
                    "${recentSmartMixGenres.size} genres"
            )
        }
    }

    private suspend fun persistCooldowns() {
        tryOrElse({ e -> Log.w(TAG, "cooldown persist failed: ${e.message}") }) {
            settingsRepository.setRecentMixTrackUris(recentSmartMixHistory.toList())
            settingsRepository.setRecentMixArtistKeys(recentSmartMixArtists.toList())
            settingsRepository.setRecentMixGenres(recentSmartMixGenres.toList())
        }
    }

    /**
     * Load the persisted cluster rotation window once per process. A failure here
     * only costs variety, never the mix, so it degrades to the in-memory window.
     */
    suspend fun hydrateClusterRotation() {
        if (clusterRotationHydrated) return
        clusterRotationHydrated = true
        tryOrElse({ e -> Log.w(TAG, "cluster rotation hydrate failed: ${e.message}") }) {
            val stored = settingsRepository.recentSeedClusterGenres.first()
            if (stored.isEmpty()) return
            // Only fill what this process has not already recorded itself.
            if (recentSeedClusterGenres.isEmpty()) {
                stored.takeLast(SEED_CLUSTER_ROTATION_DEPTH)
                    .forEach { recentSeedClusterGenres.addLast(it) }
            }
            Log.d(TAG, "cluster rotation: hydrated ${recentSeedClusterGenres.size} recent clusters")
        }
    }

    private suspend fun persistClusterRotation() {
        tryOrElse({ e -> Log.w(TAG, "cluster rotation persist failed: ${e.message}") }) {
            settingsRepository.setRecentSeedClusterGenres(recentSeedClusterGenres.toList())
        }
    }

    /**
     * Cooldown bookkeeping for a mix the server accepted, keyed strictly on
     * [QueueLoadResult.acceptedUris]. A partially accepted mix consumes only its
     * accepted half, so the tracks the listener never got a chance to hear stay
     * eligible next time.
     */
    internal suspend fun commitMixCooldowns(
        tracks: List<Track>,
        result: QueueLoadResult,
        pickedGenre: String?,
        clusterGenres: Set<String>
    ) {
        val consumed = cooldownFor(tracks, result)
        if (consumed.trackUris.isEmpty()) return
        if (result.rejectedUris.isNotEmpty()) {
            Log.d(
                TAG,
                "cooldown: committing ${consumed.trackUris.size} accepted, " +
                    "skipping ${result.rejectedUris.size} the server refused"
            )
        }
        recentSmartMixHistory.addLast(consumed.trackUris)
        while (recentSmartMixHistory.size > SMART_MIX_HISTORY_DEPTH) recentSmartMixHistory.removeFirst()

        val acceptedArtistKeys = consumed.artistKeys
        if (acceptedArtistKeys.isNotEmpty()) {
            recentSmartMixArtists.addLast(acceptedArtistKeys)
            while (recentSmartMixArtists.size > RECENT_ARTIST_HISTORY_DEPTH) recentSmartMixArtists.removeFirst()
        }
        pickedGenre?.let { picked ->
            recentSmartMixGenres.addLast(normalizeGenre(picked))
            while (recentSmartMixGenres.size > RECENT_GENRE_EXCLUSION_DEPTH) recentSmartMixGenres.removeFirst()
        }
        // The seed cluster's rotation slot is spent here too, for the same reason:
        // a cluster whose mix never reached the queue should still be reachable.
        if (clusterGenres.isNotEmpty()) {
            recentSeedClusterGenres.addLast(clusterGenres)
            while (recentSeedClusterGenres.size > SEED_CLUSTER_ROTATION_DEPTH) {
                recentSeedClusterGenres.removeFirst()
            }
            persistClusterRotation()
        }
        // Written once per accepted delivery, after the windows have been trimmed,
        // so what lands on disk is exactly what this process now holds.
        persistCooldowns()
    }

    /** Forgets every window, on disk too: another account is another library. The next build reads them again. */
    suspend fun reset() {
        recentSmartMixHistory.clear()
        recentSmartMixArtists.clear()
        recentSmartMixGenres.clear()
        recentSeedClusterGenres.clear()
        clusterRotationHydrated = false
        persistClusterRotation()
        cooldownHydrated = false
        persistCooldowns()
    }
}
