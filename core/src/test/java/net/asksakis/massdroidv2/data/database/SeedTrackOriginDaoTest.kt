package net.asksakis.massdroidv2.data.database

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import net.asksakis.massdroidv2.domain.model.PlayOrigin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A track becomes a seed of the classic Smart Mix by being chosen, not by being served. This
 * checks, on a real in-memory Room database, that one play served by any engine of the app does
 * not make a seed, and that the SQL list of those engines matches [PlayOrigin].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SeedTrackOriginDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: PlayHistoryDao

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.playHistoryDao()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun playedTrack(id: String, vararg origins: PlayOrigin): String {
        val artistUri = "library://artist/$id"
        val uri = "library://track/$id"
        dao.insertArtist(ArtistEntity(artistUri, "Act $id"))
        dao.insertTrack(TrackEntity(uri, "Song $id", duration = 240.0, score = 0.5, scoreUpdatedAt = now - day))
        dao.insertTrackArtist(TrackArtistEntity(uri, artistUri))
        origins.forEachIndexed { index, origin ->
            dao.insertPlay(
                PlayHistoryEntity(
                    trackUri = uri,
                    queueId = "q",
                    playedAt = now - day - index,
                    listenedMs = 200_000L,
                    origin = origin.stored,
                ),
            )
        }
        return uri
    }

    private suspend fun seeds(): Set<String> =
        dao.getRecentSeedTrackCandidates(since = now - 30 * day, minListenedMs = 30_000L, storedFloor = 0.0)
            .map { it.trackUri }
            .toSet()

    @Test
    fun `one play served by an engine does not make a seed, the AI mix included`() = runBlocking {
        playedTrack("smart", PlayOrigin.SMART_MIX)
        playedTrack("radio", PlayOrigin.GENRE_RADIO)
        playedTrack("ai", PlayOrigin.AI_MIX)
        val organic = playedTrack("organic", PlayOrigin.ORGANIC)
        val unknown = playedTrack("unknown", PlayOrigin.UNKNOWN)

        assertEquals(setOf(organic, unknown), seeds())
    }

    @Test
    fun `a served track the listener came back to is a seed`() = runBlocking {
        val twiceByAi = playedTrack("ai-twice", PlayOrigin.AI_MIX, PlayOrigin.AI_MIX)
        val aiThenChosen = playedTrack("ai-chosen", PlayOrigin.AI_MIX, PlayOrigin.ORGANIC)

        assertEquals(setOf(twiceByAi, aiThenChosen), seeds())
    }

    @Test
    fun `the SQL list names exactly the origins marked as generated`() {
        val generated = PlayOrigin.entries.filter { it.generated }.joinToString(", ") { "'${it.stored}'" }
        assertEquals(generated, GENERATED_ORIGINS_SQL)
    }
}
