package net.asksakis.massdroidv2.data.proximity

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The Follow Me rooms are never lost by a write that did not start from them. */
class ProximityConfigStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file: File get() = File(folder.root, "proximity_config.json")
    private val aside: File get() = File(folder.root, "proximity_config.json.corrupt")
    private val room = RoomConfig(id = "office", name = "Office", playerId = "p1", playerName = "Speaker")

    private fun store() = ProximityConfigStore(
        mockk<Context> { every { filesDir } returns folder.root },
        Json { ignoreUnknownKeys = true; coerceInputValues = true }
    )

    @Test
    fun `a change made before the config was loaded keeps the stored rooms`() = runTest {
        store().update { it.copy(rooms = listOf(room)) }

        val store = store()
        store.update { it.copy(enabled = true) }

        assertThat(store.config.value.enabled).isTrue()
        assertThat(store.config.value.rooms).containsExactly(room)
        val reloaded = store().apply { load() }
        assertThat(reloaded.config.value.rooms).containsExactly(room)
    }

    @Test
    fun `a file cut in the middle is kept aside and the change is saved`() = runTest {
        val half = "{\"enabled\":true,\"rooms\":[{\"id\":"
        file.writeText(half)

        val store = store()
        store.load()
        store.update { it.copy(enabled = true) }

        assertThat(aside.readText()).isEqualTo(half)
        assertThat(store().apply { load() }.config.value.enabled).isTrue()
    }

    @Test
    fun `a config of another version is kept and the change is dropped`() = runTest {
        // Valid JSON, but the room has no playerName, which this version requires.
        val newer = """{"enabled":true,"rooms":[{"id":"office","name":"Office","playerIds":["p1"]}]}"""
        file.writeText(newer)

        val store = store()
        store.update { it.copy(enabled = false) }

        assertThat(file.readText()).isEqualTo(newer)
        assertThat(aside.exists()).isFalse()
    }

    @Test
    fun `loading a broken file leaves it where it is`() = runTest {
        file.writeText("{ not json")

        val store = store()
        store.load()

        assertThat(store.config.value).isEqualTo(ProximityConfig())
        assertThat(file.readText()).isEqualTo("{ not json")
        assertThat(aside.exists()).isFalse()
    }
}
