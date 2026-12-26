package net.asksakis.massdroidv2.playback

import android.media.AudioManager
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CallModeEdgesTest {

    private val edges = CallModeEdges()

    /** Ringing and answering are one call, so the music is held once and resumed once. */
    @Test
    fun `a ringing call that is answered starts once and ends once`() {
        val seen = listOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_NORMAL,
            AudioManager.MODE_NORMAL,
        ).map(edges::onMode)
        assertThat(seen).containsExactly(true, null, null, false, null).inOrder()
    }

    /** A watch that begins during a call reports only its end. */
    @Test
    fun `a call that is already up when the watch starts is not a new call`() {
        edges.reset(AudioManager.MODE_IN_CALL)
        assertThat(edges.onMode(AudioManager.MODE_IN_COMMUNICATION)).isNull()
        assertThat(edges.onMode(AudioManager.MODE_NORMAL)).isFalse()
    }
}
