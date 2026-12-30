package net.asksakis.massdroidv2.data.sendspin

import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Shared Bluetooth-route helpers. The A2DP/BLE sink type triple and the
 * `bt:NAME` route-key form were duplicated across the volume coordinator, the
 * DI wiring, and the audio controller; centralising them keeps the BT route
 * model in one place.
 */

/** True if [type] is a Bluetooth audio sink (classic A2DP or LE audio). */
internal fun isBluetoothSink(type: Int): Boolean =
    type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
        type == AudioDeviceInfo.TYPE_BLE_SPEAKER

/**
 * Whether Bluetooth playback should hold off a Follow Me room switch.
 *
 * The point of the hold is "do not yank the player out from under someone who
 * is listening over Bluetooth", most obviously while driving. Both halves of
 * that matter and both used to be approximated badly: the previous rule asked
 * whether ANY Bluetooth output was *available* and whether the Sendspin client
 * was *connected to the server*.
 *
 * Neither says anything about what is actually happening. Measured on a device:
 * the audio had moved back to the phone speaker five minutes earlier
 * (`Audio route changed: BT -> SPEAKER`), Sendspin sat at `playback=IDLE`, the
 * car lock had already been released - and a confirmed room still refused to
 * select, because a Bluetooth device was merely connected somewhere. That is
 * exactly the inference the project's own rule forbids: the active route comes
 * from the routed device, never from the connected ones.
 *
 * @param routedDeviceType the device the output stream is actually bound to, or
 *   null when nothing is playing.
 * @param audioFlowing whether audio is actually flowing right now, as opposed to
 *   a client that happens to be connected.
 */
fun bluetoothHoldsRoomSwitch(routedDeviceType: Int?, audioFlowing: Boolean): Boolean =
    audioFlowing && routedDeviceType != null && isBluetoothSink(routedDeviceType)

/** The first Bluetooth sink among [devices], such as the ones a device callback reports. */
internal fun firstBluetoothSink(devices: Array<out AudioDeviceInfo>): AudioDeviceInfo? =
    devices.firstOrNull { isBluetoothSink(it.type) }

/** True if any connected output device is a Bluetooth sink. */
internal fun AudioManager.anyBluetoothSinkConnected(): Boolean =
    firstBluetoothSink(getDevices(AudioManager.GET_DEVICES_OUTPUTS)) != null

/**
 * Product name of the connected Bluetooth sink ONLY when exactly one is present,
 * else null. Used as the route-key fallback while the Oboe stream is settling: with
 * a single sink it is unambiguous, but with multiple connected sinks `firstOrNull`
 * would pick an arbitrary one (maybe not the routed device), so we defer to the
 * authoritative Oboe-routed name instead of guessing.
 */
internal fun AudioManager.soleBluetoothSinkName(): String? =
    getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .filter { isBluetoothSink(it.type) }
        .singleOrNull()
        ?.productName?.toString()

/**
 * `bt:NAME` route keys for EVERY connected Bluetooth sink (there can be several during a connect
 * handshake, e.g. a head unit's A2DP + LE endpoints, or the car plus paired buds). Used by the
 * car-audio pin to decide "is a car-flagged device connected?" without depending on the single
 * routed name, which is transiently null while the Oboe stream settles on connect.
 */
internal fun AudioManager.connectedBtSinkKeys(): List<String> =
    getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .filter { isBluetoothSink(it.type) }
        .mapNotNull { it.productName?.toString() }
        .map { "bt:$it" }

/**
 * The Bluetooth sink the output plays to: the device with the id the output stream is bound to
 * ([routedDeviceId]), else the only connected sink, else null. The id tells apart two sinks with
 * the same name, which a lookup by name cannot.
 */
internal fun AudioManager.routedBluetoothSink(routedDeviceId: Int?): AudioDeviceInfo? {
    val sinks = getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isBluetoothSink(it.type) }
    return sinks.firstOrNull { routedDeviceId != null && it.id == routedDeviceId } ?: sinks.singleOrNull()
}

/**
 * An identity for remembering one Bluetooth device: its MAC address when Android gives a real
 * one (API 28 and later), else `bt:NAME`, else null. The MAC tells apart two devices with the same
 * name and works for a device without one. The route keys of the calibration and the car volume
 * pin stay on the name; this identity is only for recognising the same device again.
 */
internal fun bluetoothSinkIdentity(device: AudioDeviceInfo): String? {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
        val address = runCatching { device.address }.getOrNull()
        if (address != null && isRealMacAddress(address)) return "mac:${address.uppercase()}"
    }
    return device.productName?.toString()?.takeIf { it.isNotBlank() }?.let { "bt:$it" }
}

/** A MAC address that names a device, not the empty or anonymised one Android may return. */
internal fun isRealMacAddress(address: String): Boolean =
    MAC_ADDRESS.matches(address) && address != "00:00:00:00:00:00" && !address.equals("02:00:00:00:00:00", ignoreCase = true)

private val MAC_ADDRESS = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
