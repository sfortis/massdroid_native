package net.asksakis.massdroidv2.data.ai.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The SQL of the AI cache on a real in-memory Room database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiCacheDaoTest {

    private lateinit var db: AiCacheDatabase
    private lateinit var dao: AiCacheDao

    private val now = 1_800_000_000_000L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AiCacheDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.aiCacheDao()
    }

    @After
    fun tearDown() = db.close()

    private fun found(server: String, title: String, at: Long) = AiTrackResolutionEntity(
        server, "act", title, "library://track/$title", at,
        artistUri = "library://artist/1", artistName = "Act", title = "Title $title",
    )

    private fun mix(server: String, at: Long, theme: String? = "theme $at") = AiMixLogEntity(
        serverId = server,
        createdAt = at,
        model = "m",
        theme = theme,
        artists = listOf("A", "B, C"),
        uris = listOf("u1"),
        callMs = 900,
    )

    @Test
    fun `a resolution is read back whole, per server, and a new answer replaces it`() = runBlocking {
        val row = found("s1", "one", now)
        dao.putResolution(row)
        dao.putResolution(AiTrackResolutionEntity("s2", "act", "one", null, now))

        assertEquals(row, dao.resolution("s1", "act", "one"))
        assertNull(dao.resolution("s2", "act", "one")!!.uri)
        assertNull(dao.resolution("s3", "act", "one"))

        dao.putResolution(row.copy(uri = "library://track/other", createdAt = now + 1))
        assertEquals("library://track/other", dao.resolution("s1", "act", "one")!!.uri)
    }

    @Test
    fun `the sweep removes found rows and not found rows by their own age`() = runBlocking {
        val foundCutoff = AiCacheTtl.foundCutoff(now)
        val notFoundCutoff = AiCacheTtl.notFoundCutoff(now)
        dao.putResolution(found("s1", "found-old", foundCutoff - 1))
        dao.putResolution(found("s1", "found-kept", foundCutoff))
        dao.putResolution(found("s1", "found-week-old", notFoundCutoff - 1))
        dao.putResolution(AiTrackResolutionEntity("s1", "act", "missing-old", null, notFoundCutoff - 1))
        dao.putResolution(AiTrackResolutionEntity("s1", "act", "missing-kept", null, notFoundCutoff))

        assertEquals(2, dao.deleteExpiredResolutions(foundCutoff, notFoundCutoff))

        val left = listOf("found-old", "found-kept", "found-week-old", "missing-old", "missing-kept")
            .filter { dao.resolution("s1", "act", it) != null }
        assertEquals(listOf("found-kept", "found-week-old", "missing-kept"), left)
    }

    @Test
    fun `recent mixes are the newest of one server, with their lists intact`() = runBlocking {
        (1..4).forEach { dao.logMix(mix("s1", now + it)) }
        dao.logMix(mix("s2", now + 100, theme = null))

        val recent = dao.recentMixes("s1", 3)

        assertEquals(listOf(now + 4, now + 3, now + 2), recent.map { it.createdAt })
        assertEquals(listOf("A", "B, C"), recent.first().artists)
        assertEquals(listOf("u1"), recent.first().uris)
        assertNull(dao.recentMixes("s2", 3).single().theme)
    }

    @Test
    fun `the log keeps the newest rows of each server and leaves the other server alone`() = runBlocking {
        (1..3).forEach { dao.logMix(mix("s2", now + it), keep = 5) }
        (1..8).forEach { dao.logMix(mix("s1", now + it), keep = 5) }

        assertEquals((8 downTo 4).map { now + it }, dao.recentMixes("s1", 100).map { it.createdAt })
        assertEquals(3, dao.recentMixes("s2", 100).size)
    }

    @Test
    fun `clear all empties both tables`() = runBlocking {
        dao.putResolution(found("s1", "one", now))
        dao.logMix(mix("s1", now))
        dao.clearAll()
        assertNull(dao.resolution("s1", "act", "one"))
        assertEquals(emptyList<AiMixLogEntity>(), dao.recentMixes("s1", 10))
    }

    @Test
    fun `a row keeps every credited artist, and one row can be removed alone`() = runBlocking {
        val row = found("s1", "one", now).copy(artistNames = "Act, Guest", artistUris = listOf("library://artist/1", "library://artist/2"))
        dao.putResolution(row)
        dao.putResolution(found("s1", "two", now))
        assertEquals(row, dao.resolution("s1", "act", "one"))

        dao.deleteResolution("s1", "act", "one")
        assertNull(dao.resolution("s1", "act", "one"))
        assertEquals("library://track/two", dao.resolution("s1", "act", "two")?.uri)
    }

    @Test
    fun `the columns added for the AI mix are read back`() = runBlocking {
        val row = AiTrackResolutionEntity("s1", "act", "one", null, now, altTitleKey = "ena", appVersion = 51001)
        dao.putResolution(row)
        assertEquals(row, dao.resolution("s1", "act", "one"))

        dao.logMix(mix("s1", now).copy(name = "Night Drive", tracks = listOf("A - One"), described = true))
        val logged = dao.recentMixes("s1", 1).single()
        assertEquals("Night Drive", logged.name)
        assertEquals(listOf("A - One"), logged.tracks)
        assertEquals(true, logged.described)
    }
}
