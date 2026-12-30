package net.asksakis.massdroidv2.data.websocket

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class WebSocketUrlTest {

    @Test
    fun `the scheme follows the server and the port and the path stay`() {
        assertThat(webSocketUrl("http://192.168.1.5:8095", "ws")).isEqualTo("ws://192.168.1.5:8095/ws")
        assertThat(webSocketUrl("https://ma.example.com/", "sendspin")).isEqualTo("wss://ma.example.com/sendspin")
        assertThat(webSocketUrl("HTTPS://ma.example.com/music/", "ws")).isEqualTo("wss://ma.example.com/music/ws")
    }

    @Test
    fun `an address that is already a WebSocket address keeps its scheme`() {
        assertThat(webSocketUrl("wss://ma.example.com", "ws")).isEqualTo("wss://ma.example.com/ws")
    }
}
