package net.asksakis.massdroidv2.data.database

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import net.asksakis.massdroidv2.domain.model.PlayOrigin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The SQL of the AI Smart Mix material queries on a real in-memory Room database. What the
 * rows mean is decided in `aiMaterialPools` and tested there; this checks which rows the
 * queries select and how they name the artists of a track.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiMaterialDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: PlayHistoryDao

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private val since = now - 90 * day

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.playHistoryDao()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun artist(id: String, name: String): String {
        val uri = "library://artist/$id"
        dao.insertArtist(ArtistEntity(uri, name))
        return uri
    }

    /** A track whose artists are inserted in the order given, so the first one has the lowest rowid. */
    private suspend fun track(
        id: String,
        vararg artistUris: String,
        score: Double = 0.5,
        scoreUpdatedAt: Long = now - day,
        dislikedAt: Long? = null,
    ): String {
        val uri = "library://track/$id"
        dao.insertTrack(
            TrackEntity(uri, "Song $id", duration = 240.0, score = score, scoreUpdatedAt = scoreUpdatedAt, dislikedAt = dislikedAt),
        )
        for (artistUri in artistUris) dao.insertTrackArtist(TrackArtistEntity(uri, artistUri))
        return uri
    }

    private suspend fun feedback(trackUri: String, action: String, at: Long) =
        dao.insertSmartFeedback(SmartFeedbackEntity(trackUri = trackUri, action = action, signal = 1.0, createdAt = at))

    private suspend fun play(trackUri: String, origin: PlayOrigin, listenedMs: Long?, at: Long = now - day) =
        dao.insertPlay(
            PlayHistoryEntity(trackUri = trackUri, queueId = "q", playedAt = at, listenedMs = listenedMs, origin = origin.stored),
        )

    @Test
    fun `liked tracks are the ones liked in the window, not unliked after it and not disliked`() = runBlocking {
        val a = artist("a", "Act A")
        feedback(track("liked", a), "like", now - 10 * day)
        feedback(track("old-like", a), "like", now - 120 * day)
        track("unliked", a).let {
            feedback(it, "like", now - 10 * day)
            feedback(it, "unlike", now - 5 * day)
        }
        track("liked-again", a).let {
            feedback(it, "like", now - 20 * day)
            feedback(it, "unlike", now - 10 * day)
            feedback(it, "like", now - 5 * day)
        }
        feedback(track("disliked", a, dislikedAt = now - day), "like", now - 10 * day)
        track("never-liked", a)

        val rows = dao.getAiMaterialLiked(since)

        assertEquals(setOf("library://track/liked", "library://track/liked-again"), rows.map { it.trackUri }.toSet())
        assertEquals("each track once", rows.size, rows.map { it.trackUri }.distinct().size)
        assertNull(rows.first().origin)
    }

    @Test
    fun `a track is named by its first artist and lists every credited artist`() = runBlocking {
        val main = artist("main", "Tyler, the Creator")
        val guest = artist("guest", "Simon & Garfunkel")
        feedback(track("duet", main, guest), "like", now - day)

        val row = dao.getAiMaterialLiked(since).single()

        assertEquals("Tyler, the Creator", row.artistName)
        assertEquals(main, row.artistUri)
        assertEquals(listOf("Tyler, the Creator", "Simon & Garfunkel"), row.creditedNames!!.split(AI_MATERIAL_CREDIT_SEPARATOR))
        assertEquals(listOf(main, guest), row.creditedUris!!.split(AI_MATERIAL_CREDIT_SEPARATOR))
    }

    @Test
    fun `played rows are one per track and origin with the longest listen`() = runBlocking {
        val a = artist("a", "Act A")
        val both = track("both", a)
        play(both, PlayOrigin.ORGANIC, 40_000)
        play(both, PlayOrigin.ORGANIC, 90_000)
        play(both, PlayOrigin.UNKNOWN, 200_000)
        play(both, PlayOrigin.SMART_MIX, null)
        play(track("old", a), PlayOrigin.ORGANIC, 90_000, at = now - 100 * day)
        play(track("disliked", a, dislikedAt = now), PlayOrigin.ORGANIC, 90_000)
        play(track("no-score", a, score = 0.0), PlayOrigin.ORGANIC, 90_000)

        val rows = dao.getAiMaterialPlayed(since)

        assertEquals(setOf(both), rows.map { it.trackUri }.toSet())
        val byOrigin = rows.associate { it.origin to it.listenedMs }
        assertEquals(mapOf("organic" to 90_000L, "unknown" to 200_000L, "smart_mix" to 0L), byOrigin)
        assertEquals(240.0, rows.first().duration!!, 0.0)
        assertEquals("Act A", rows.first().creditedNames)
    }

    @Test
    fun `long-term rows are every positive score untouched since the window, unranked`() = runBlocking {
        val a = artist("a", "Act A")
        val old = (1..3).map { track("old$it", a, score = 0.2 * it, scoreUpdatedAt = now - (100 + it) * day) }
        track("recent", a, scoreUpdatedAt = now - 10 * day)
        track("negative", a, score = -0.4, scoreUpdatedAt = now - 200 * day)
        track("disliked", a, scoreUpdatedAt = now - 200 * day, dislikedAt = now - 150 * day)

        val rows = dao.getAiMaterialLongTerm(before = since)

        assertEquals(old.toSet(), rows.map { it.trackUri }.toSet())
        assertEquals(now - 101 * day, rows.single { it.trackUri == old.first() }.scoreUpdatedAt)
    }

    @Test
    fun `disliked artist names are the primary artists, each once, newest first, cut after the dedupe`() = runBlocking {
        val a = artist("a", "Act A")
        val b = artist("b", "Act B")
        val c = artist("c", "Act C")
        val guest = artist("guest", "Guest")
        track("a1", a, dislikedAt = now - 5 * day)
        track("a2", a, guest, dislikedAt = now - day)
        track("b1", b, dislikedAt = now - 2 * day)
        track("c1", c, dislikedAt = now - 9 * day)
        track("fine", guest)

        assertEquals(listOf("Act A", "Act B", "Act C"), dao.getRecentlyDislikedArtistNames(10))
        // The three newest disliked tracks are by two artists. A limit applied to tracks, before
        // the names are made unique, would return only Act A and Act B here.
        assertEquals(listOf("Act A", "Act B", "Act C"), dao.getRecentlyDislikedArtistNames(3))
        assertEquals(listOf("Act A", "Act B"), dao.getRecentlyDislikedArtistNames(2))
    }

    @Test
    fun `played tracks are those of the period, once each, in the asked order`() = runBlocking {
        val a = artist("a", "Act A")
        val often = track("often", a, artist("guest", "Guest"))
        val last = track("last", a)
        repeat(3) { play(often, PlayOrigin.UNKNOWN, 200_000L, at = now - day + it) }
        play(last, PlayOrigin.ORGANIC, null, at = now - day + 100)
        play(track("before", a), PlayOrigin.ORGANIC, 200_000L, at = now - 2 * day)
        play(track("at-the-end", a), PlayOrigin.ORGANIC, 200_000L, at = now)
        play(track("rejected", a, dislikedAt = now), PlayOrigin.ORGANIC, 200_000L, at = now - day)

        val recent = dao.getAiPlayedTracks(now - day, now, mostPlayed = false, limit = 10)
        assertEquals(listOf(last, often), recent.map { it.trackUri })
        assertEquals(listOf(1, 3), recent.map { it.plays })
        assertEquals(now - day + 2, recent.last().lastPlayedAt)
        assertEquals("Act A", recent.last().artistName)
        assertEquals("Act A\u001FGuest", recent.last().creditedNames)
        assertEquals(listOf(often), dao.getAiPlayedTracks(now - day, now, mostPlayed = true, limit = 1).map { it.trackUri })
    }
}
