package net.asksakis.massdroidv2.data.sendspin

import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.junit.Test

/** LE Audio devices are Bluetooth outputs too: they select Sendspin and take the car's commands. */
class BluetoothSinkTest {

    private fun device(outputType: Int): AudioDeviceInfo = mockk { every { type } returns outputType }

    private fun managerWith(vararg types: Int): AudioManager = mockk {
        every { getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns types.map(::device).toTypedArray()
    }

    @Test
    fun `an LE Audio headset or speaker counts as a connected Bluetooth output`() {
        val phone = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        assertThat(managerWith(phone, AudioDeviceInfo.TYPE_BLE_HEADSET).anyBluetoothSinkConnected()).isTrue()
        assertThat(managerWith(phone, AudioDeviceInfo.TYPE_BLE_SPEAKER).anyBluetoothSinkConnected()).isTrue()
        assertThat(managerWith(phone, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).anyBluetoothSinkConnected()).isTrue()
    }

    @Test
    fun `a wired output and the call channel are not Bluetooth music outputs`() {
        val outputs = managerWith(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        )
        assertThat(outputs.anyBluetoothSinkConnected()).isFalse()
    }

    @Test
    fun `the added LE Audio device is found among the others`() {
        val headset = device(AudioDeviceInfo.TYPE_BLE_HEADSET)
        val added = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO), headset)
        assertThat(firstBluetoothSink(added)).isSameInstanceAs(headset)
    }
}
