package net.asksakis.massdroidv2.data.repository

import io.mockk.mockk
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.data.websocket.ServerPlayer
import net.asksakis.massdroidv2.domain.model.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The members of a group, read from every shape of player the server has sent. MA 2.11.0 sends
 * `group_members` only, MA 2.10 sends it together with the older `group_childs`, and servers
 * before the rename send `group_childs` only.
 */
class ServerPlayerGroupMembersTest {

    // The settings of the app's own Json (AppModule).
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private fun player(fields: String, type: String = "player"): Player =
        json.decodeFromString<ServerPlayer>(
            """{"player_id": "leader", "type": "$type", "group_volume": 40 $fields}""",
        ).toDomain(mockk<ImageUrlResolver>(relaxed = true))

    @Test
    fun `a 2_11 player with group_members only has its members`() {
        val player = player(""", "group_members": ["a", "b"]""", type = "group")
        assertEquals(listOf("a", "b"), player.groupChilds)
    }

    @Test
    fun `a 2_10 player with both keys has its members once`() {
        val player = player(""", "group_members": ["a", "b"], "group_childs": ["a", "b"]""")
        assertEquals(listOf("a", "b"), player.groupChilds)
    }

    @Test
    fun `an older player with group_childs only has its members`() {
        val player = player(""", "group_childs": ["a", "b"]""")
        assertEquals(listOf("a", "b"), player.groupChilds)
    }

    @Test
    fun `group_members wins when the two keys differ, also when it is empty`() {
        assertEquals(listOf("a"), player(""", "group_members": ["a"], "group_childs": ["a", "b"]""").groupChilds)
        assertEquals(emptyList<String>(), player(""", "group_members": [], "group_childs": ["a", "b"]""").groupChilds)
    }

    @Test
    fun `a null group_members falls back to group_childs`() {
        assertEquals(listOf("a"), player(""", "group_members": null, "group_childs": ["a"]""").groupChilds)
    }

    @Test
    fun `a player with neither key has no members`() {
        assertEquals(emptyList<String>(), player("").groupChilds)
    }

    @Test
    fun `a sync leader keeps its group volume on every shape, and a single player has none`() {
        assertEquals(40, player(""", "group_members": ["a"]""").groupVolume)
        assertEquals(40, player(""", "group_childs": ["a"]""").groupVolume)
        assertNull(player("").groupVolume)
        assertNull(player(""", "group_members": []""").groupVolume)
    }
}
