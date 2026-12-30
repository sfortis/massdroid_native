package net.asksakis.massdroidv2.data.repository

import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import net.asksakis.massdroidv2.data.websocket.ServerPlayer
import net.asksakis.massdroidv2.domain.model.CrossfadeMode
import net.asksakis.massdroidv2.domain.model.IntSetting
import net.asksakis.massdroidv2.domain.model.OutputProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How a player's settings are read out of its MA config.
 *
 * A plain player carries an entry under its bare key. A universal player carries one copy per
 * output protocol, wrapped as `<protocol>||protocol||<entry>`, and only the copy of the protocol
 * the player actually outputs through is the one to show and to write: a stereo-pair speaker
 * whose left/right setting landed on a disabled protocol would keep playing both channels while
 * the app claimed otherwise.
 */
class PlayerConfigParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun values(raw: String): JsonObject = json.parseToJsonElement(raw).jsonObject

    /** Parses a `config/players/get` answer whose `values` are the given entries. */
    private fun parse(valuesRaw: String) =
        PlayerConfigParser.parse(values("""{"player_id":"p1","name":"Kitchen","values":$valuesRaw}"""))

    private val channelEntry = """
        {"type":"string","value":"%s","default_value":"stereo","options":[
          {"value":"stereo","title":"Stereo (both channels)"},
          {"value":"left","title":"Left channel only"},
          {"value":"right","title":"Right channel only"},
          {"value":"mono","title":"Mono (both channels)"}
        ]}
    """.trimIndent()

    @Test
    fun `a plain player reads the bare key with its options`() {
        val config = parse("""{"output_channels": ${channelEntry.format("left")}}""")

        assertEquals("output_channels", config.outputChannelsKey)
        assertEquals("left", config.outputChannels)
        assertEquals(listOf("stereo", "left", "right", "mono"), config.outputChannelsOptions.map { it.value })
        assertEquals("Left channel only", config.outputChannelsOptions[1].title)
    }

    @Test
    fun `a universal player's Sendspin format is read from its protocol entry`() {
        val config = parse(
            """{
              "preferred_output_protocol": {"value": "auto"},
              "sp_a||protocol||enabled": {"value": true},
              "sp_a||protocol||preferred_sendspin_format": {"value": "flac:48000:16:2", "options": [
                {"value": "automatic", "title": "Automatic"},
                {"value": "flac:48000:16:2", "title": "FLAC 48 kHz"}
              ]}
            }"""
        )

        assertEquals("sp_a||protocol||preferred_sendspin_format", config.sendspinFormatKey)
        assertEquals("flac:48000:16:2", config.sendspinFormat)
        assertEquals(listOf("automatic", "flac:48000:16:2"), config.sendspinFormatOptions.map { it.value })
    }

    @Test
    fun `a player without the entry reports none`() {
        val config = parse("""{"volume_control":{"value":"native"}}""")

        assertNull(config.outputChannelsKey)
        assertNull(config.outputChannels)
        assertNull(config.sendspinFormatKey)
        assertEquals(emptyList<String>(), config.outputChannelsOptions.map { it.value })
    }

    @Test
    fun `a universal player uses the protocol named as preferred output`() {
        // The non-preferred protocol comes first, so a first-match lookup would pick it.
        val values = values(
            """{
              "preferred_output_protocol": {"value": "sp_b"},
              "sp_a||protocol||enabled": {"value": true},
              "sp_a||protocol||output_channels": {"value": "stereo"},
              "sp_b||protocol||enabled": {"value": true},
              "sp_b||protocol||output_channels": {"value": "right"}
            }"""
        )

        val key = PlayerConfigParser.resolveProtocolConfigKey(values, "output_channels")

        assertEquals("sp_b||protocol||output_channels", key)
    }

    @Test
    fun `on automatic protocol choice the first enabled protocol wins`() {
        val values = values(
            """{
              "preferred_output_protocol": {"value": "auto"},
              "sp_a||protocol||enabled": {"value": false},
              "sp_a||protocol||output_channels": {"value": "stereo"},
              "sp_b||protocol||enabled": {"value": true},
              "sp_b||protocol||output_channels": {"value": "left"}
            }"""
        )

        val key = PlayerConfigParser.resolveProtocolConfigKey(values, "output_channels")

        assertEquals("sp_b||protocol||output_channels", key)
    }

    @Test
    fun `a protocol copy that only inherits leaves the native key in charge`() {
        // The server fills a protocol entry the player has nothing stored for with the
        // native value, so equal values mean no override and the native key is the one
        // to write: writing it is what reaches every protocol.
        val values = values(
            """{
              "output_channels": {"value": "mono"},
              "sp_a||protocol||output_channels": {"value": "mono"}
            }"""
        )

        assertEquals("output_channels", PlayerConfigParser.resolveProtocolConfigKey(values, "output_channels"))
    }

    @Test
    fun `a protocol copy that differs is an override and wins over the native key`() {
        // MA applies the rendering player's own stored value over the parent's, so this
        // speaker plays its left channel whatever the native entry says. Writing the
        // native key here would leave the app showing a value nobody hears.
        val values = values(
            """{
              "output_channels": {"value": "mono"},
              "sp_a||protocol||output_channels": {"value": "left"}
            }"""
        )

        assertEquals(
            "sp_a||protocol||output_channels",
            PlayerConfigParser.resolveProtocolConfigKey(values, "output_channels")
        )
    }

    @Test
    fun `among several overrides the preferred protocol still wins`() {
        // The non-preferred override comes first, so a first-match lookup would pick it.
        val values = values(
            """{
              "output_channels": {"value": "stereo"},
              "preferred_output_protocol": {"value": "sp_b"},
              "sp_a||protocol||output_channels": {"value": "mono"},
              "sp_b||protocol||output_channels": {"value": "right"}
            }"""
        )

        assertEquals(
            "sp_b||protocol||output_channels",
            PlayerConfigParser.resolveProtocolConfigKey(values, "output_channels")
        )
    }

    @Test
    fun `with nothing preferred or enabled the only wrapped copy is still found`() {
        val values = values("""{"sp_a||protocol||output_channels": {"value": "left"}}""")

        assertEquals(
            "sp_a||protocol||output_channels",
            PlayerConfigParser.resolveProtocolConfigKey(values, "output_channels")
        )
    }

    /** The entries MA lists for a Sendspin output bridged over Cast while the Cast device is idle. */
    private val idleCastSendspin = """
        "spb_a||protocol||sendspin_cast_experimental": {"type": "alert", "category": "protocol_sendspin", "value": null},
        "spb_a||protocol||enabled": {"type": "boolean", "category": "protocol_sendspin", "value": true}
    """.trimIndent()

    @Test
    fun `an idle Sendspin over Cast output waits for playback to show its delay`() {
        val config = parse("""{"output_channels": ${channelEntry.format("left")}, $idleCastSendspin}""")

        assertNull(config.sendspinStaticDelayKey)
        assertTrue(config.sendspinDelayWaitsForPlayback)
    }

    @Test
    fun `a playing Sendspin over Cast output has its delay`() {
        val config = parse(
            """{$idleCastSendspin,
              "spb_a||protocol||sendspin_static_delay": {"type": "integer", "category": "protocol_sendspin", "value": 415}
            }"""
        )

        assertEquals("spb_a||protocol||sendspin_static_delay", config.sendspinStaticDelayKey)
        assertEquals(415, config.sendspinStaticDelayMs)
        assertFalse(config.sendspinDelayWaitsForPlayback)
    }

    @Test
    fun `a registered Sendspin output without a delay entry does not wait for playback`() {
        val config = parse(
            """{
              "sp_a||protocol||enabled": {"type": "boolean", "category": "protocol_sendspin", "value": true},
              "sp_a||protocol||preferred_sendspin_format": {"type": "string", "category": "protocol_sendspin", "value": "automatic"}
            }"""
        )

        assertFalse(config.sendspinDelayWaitsForPlayback)
    }

    @Test
    fun `a disabled Sendspin output does not wait for playback`() {
        val config = parse(
            """{"spb_a||protocol||enabled": {"type": "boolean", "category": "protocol_sendspin", "value": false}}"""
        )

        assertFalse(config.sendspinDelayWaitsForPlayback)
    }

    @Test
    fun `sync adjust is read for every output that has one`() {
        val config = parse(
            """{
              "sync_adjust": {"type": "integer", "value": -10},
              "apf0||protocol||sync_adjust": {"type": "integer", "value": 40},
              "apf0||protocol||enabled": {"type": "boolean", "category": "protocol_airplay", "value": true}
            }"""
        )

        assertEquals(
            mapOf(
                "native" to IntSetting("sync_adjust", -10),
                "apf0" to IntSetting("apf0||protocol||sync_adjust", 40),
            ),
            config.syncAdjust
        )
    }

    @Test
    fun `crossfade and normalization of a server before 2_10 are read from the player`() {
        val config = parse(
            """{
              "smart_fades_mode": {"type": "string", "value": "smart_crossfade", "default_value": "disabled"},
              "volume_normalization": {"type": "boolean", "value": null, "default_value": true}
            }"""
        )

        assertEquals(CrossfadeMode.SMART, config.crossfadeMode)
        assertEquals(true, config.volumeNormalization)
    }

    @Test
    fun `a server that moved them to the queue reports none on the player`() {
        val config = parse("""{"crossfade_different_sample_rates": {"type": "boolean", "value": true}}""")

        assertNull(config.crossfadeMode)
        assertNull(config.volumeNormalization)
    }

    @Test
    fun `a Sonos with an override on every protocol writes the enabled one`() {
        // The answer of a Sonos S1 on MA 2.11: it plays natively, and AirPlay and UPnP carry a
        // stored channel of their own.
        val config = parse(
            """{
              "preferred_output_protocol": {"value": "native", "default_value": "native"},
              "output_codec": {"value": "flac", "options": ["flac", "mp3"]},
              "output_channels": ${channelEntry.format("stereo")},
              "apf0||protocol||enabled": {"category": "protocol_airplay", "value": true},
              "apf0||protocol||sync_adjust": {"type": "integer", "value": -45, "default_value": 0},
              "apf0||protocol||output_channels": ${channelEntry.format("right")},
              "uui0||protocol||enabled": {"category": "protocol_dlna", "value": true},
              "uui0||protocol||output_channels": ${channelEntry.format("right")}
            }"""
        )

        assertEquals("apf0||protocol||output_channels", config.outputChannelsKey)
        assertEquals("right", config.outputChannels)
        assertEquals("FLAC", config.outputCodecOptions.first().title)
        assertNull(config.sendspinStaticDelayKey)
    }

    @Test
    fun `a value that was never stored reads as its default`() {
        val config = parse(
            """{
              "spb_a||protocol||sendspin_static_delay": {"type": "integer", "value": null, "default_value": 130},
              "spb_a||protocol||sendspin_sync_delay": {"type": "integer", "value": -20, "default_value": 15}
            }"""
        )

        assertEquals(130, config.sendspinStaticDelayMs)
        assertEquals("spb_a||protocol||sendspin_sync_delay", config.sendspinSyncDelayKey)
        assertEquals(-20, config.sendspinSyncDelayMs)
        assertEquals(15, config.sendspinSyncDelayDefault)
    }

    @Test
    fun `an answer with no settings or with odd ones still has the name`() {
        val odd = """{"name": null, "default_name": "Hall", "values": {"output_channels": [1], "output_codec": {"options": 3}}}"""

        assertEquals("Hall", PlayerConfigParser.parse(values(odd)).name)
        assertEquals("Hall", PlayerConfigParser.parse(values("""{"default_name": "Hall"}""")).name)
    }

    @Test
    fun `a player's outputs are read from output_protocols`() {
        val server = json.decodeFromString<ServerPlayer>(
            """{"player_id": "p1", "output_protocols": [
              {"output_protocol_id": "native", "name": "SONOS S1", "protocol_domain": "sonos_s1", "is_native": true, "derived_from": null},
              {"output_protocol_id": "spb_f0", "name": "Sendspin", "protocol_domain": "sendspin", "is_native": false, "derived_from": "apf0"}
            ]}"""
        )

        val player = server.toDomain(imageResolver = mockk(relaxed = true))

        assertEquals(
            listOf(
                OutputProtocol("native", "sonos_s1"),
                OutputProtocol("spb_f0", "sendspin", derivedFrom = "apf0"),
            ),
            player.outputProtocols
        )
    }

    @Test
    fun `an output without an id is dropped and the player still decodes`() {
        val server = json.decodeFromString<ServerPlayer>(
            """{"player_id": "p1", "active_output_protocol": "spb_ac", "output_protocols": [
              {"name": "Broken", "protocol_domain": "airplay"},
              {"output_protocol_id": "spb_ac", "protocol_domain": "sendspin", "derived_from": "native"}
            ]}"""
        )

        val player = server.toDomain(imageResolver = mockk(relaxed = true))

        assertEquals(listOf(OutputProtocol("spb_ac", "sendspin", derivedFrom = "native")), player.outputProtocols)
        assertEquals("spb_ac", player.activeOutputProtocol)
    }
}
