package net.asksakis.massdroidv2.data.websocket

import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import net.asksakis.massdroidv2.util.PersistentLogcatWriter
import org.junit.Test
import java.util.regex.Pattern

/**
 * What the per-command outbound trace is allowed to write down.
 *
 * `auth/login` sends username, password and device name in one object, about 82
 * characters, so the previous "truncate to 120" left the password in the log
 * whole. That log is what users attach to bug reports, and the Share logs button
 * now sends a day of it, so the value has to be removed rather than clipped.
 */
class CommandLogRedactionTest {

    private val client = MaWebSocketClient(
        baseOkHttpClient = mockk<OkHttpClient>(relaxed = true),
        json = Json { ignoreUnknownKeys = true },
    )

    @Test
    fun `a login password never reaches the log`() {
        val rendered = client.redactSecrets(
            "auth/login",
            buildJsonObject {
                put("username", "someuser")
                put("password", "a-real-password-123")
                put("device_name", "MassDroid")
            }
        )

        assertThat(rendered).doesNotContain("a-real-password-123")
        // The username goes too: it identifies the reporter's account and the
        // command name already says a login was attempted.
        assertThat(rendered).doesNotContain("someuser")
        assertThat(rendered).contains("<redacted>")
    }

    @Test
    fun `an auth token never reaches the log`() {
        val rendered = client.redactSecrets(
            "auth",
            buildJsonObject {
                put("token", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJzZm9ydGlzIn0.s1gn4tur3")
                put("device_name", "MassDroid")
            }
        )

        assertThat(rendered).doesNotContain("eyJ")
        assertThat(rendered).contains("<redacted>")
    }

    @Test
    fun `a Sendspin pairing token never reaches the log`() {
        // The token carries the pairing PSK, which admits a pairing until it completes.
        val rendered = client.redactSecrets(
            "sendspin/pair_web_player",
            buildJsonObject { put("pairing_token", "SP:0ABCDEFGHIJKLMNOP") }
        )

        assertThat(rendered).doesNotContain("SP:0")
        assertThat(rendered).contains("<redacted>")
    }

    @Test
    fun `the login of a station added by its address never reaches the log`() {
        val rendered = client.redactSecrets(
            "player_queues/play_media",
            buildJsonObject {
                put("queue_id", "5046ad54")
                put("media", "builtin://radio/https://me:s3cret@radio.example/live?access=abc123")
            }
        )

        assertThat(rendered).contains("builtin://radio/https://radio.example/live")
        assertThat(rendered).contains("5046ad54")
        assertThat(rendered).doesNotContain("s3cret")
        assertThat(rendered).doesNotContain("abc123")
    }

    @Test
    fun `an error text keeps its words and loses the login of an address in it`() {
        val text = MediaIdentity.withoutAddressLogins("No item at 'rtsp://me:s3cret@cam.example/a' was found")

        assertThat(text).isEqualTo("No item at 'rtsp://cam.example/a' was found")
        assertThat(MediaIdentity.withoutAddressLogins("No playable item in library://track/5"))
            .isEqualTo("No playable item in library://track/5")
    }

    @Test
    fun `ordinary command arguments are left readable`() {
        val rendered = client.redactSecrets(
            "players/cmd/volume_set",
            buildJsonObject {
                put("player_id", "5046ad54")
                put("volume_level", 40)
            }
        )

        assertThat(rendered).contains("5046ad54")
        assertThat(rendered).contains("40")
        assertThat(rendered).doesNotContain("<redacted>")
    }

    @Test
    fun `an apostrophe does not end the address, and an address inside another one loses its login too`() {
        val login = MediaIdentity.withoutAddressLogins("Playing https://me:it's-secret@host.example/live now")
        val query = MediaIdentity.withoutAddressLogins("Playing https://host.example/live?token=ab'cd now")
        val server = MediaIdentity.withoutAddressLogins("connecting to wss://me:s3cret@ma.example/sendspin")
        val relay = MediaIdentity.withoutAddressLogins("https://relay.example/https://me:s3cret@host.example/live")

        assertThat(login).isEqualTo("Playing https://host.example/live now")
        assertThat(query).matches("Playing https://host\\.example/live#[0-9a-f]+ now")
        assertThat(server).isEqualTo("connecting to wss://ma.example/sendspin")
        assertThat(relay).isEqualTo("https://relay.example/https://host.example/live")
    }

    @Test
    fun `a shared log holds no login, and every other byte of it stays`() {
        val log = "12:00 Playing builtin://radio/https://me:s3cret@host.example/live\n12:01 Μουσική library://track/5\n"
        val shared = java.io.ByteArrayOutputStream()

        PersistentLogcatWriter.copyWithoutLogins(log.toByteArray().inputStream(), shared)

        assertThat(shared.toString("UTF-8"))
            .isEqualTo("12:00 Playing builtin://radio/https://host.example/live\n12:01 Μουσική library://track/5\n")
    }

    /**
     * "à" holds the byte 0xA0, a no-break space when the log is read byte by byte. Android counts
     * that as a blank and the desktop does not, unless the pattern asks for Unicode classes.
     */
    @Test
    fun `an address in a log goes on after a letter that holds a no-break space`() {
        val asOnAndroid = MediaIdentity.ADDRESS_IN_TEXT.toPattern().run {
            Pattern.compile(pattern(), flags() or Pattern.UNICODE_CHARACTER_CLASS)
        }
        val line = "Playing https://à:s3cret@host.example/live".toByteArray().toString(Charsets.ISO_8859_1)

        val match = asOnAndroid.matcher(line)

        assertThat(match.find()).isTrue()
        assertThat(match.group()).contains("s3cret@host.example/live")
    }
}
