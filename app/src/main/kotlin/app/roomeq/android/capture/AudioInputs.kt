package app.roomeq.android.capture

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager

object AudioInputs {
    private val typeNames = mapOf(
        AudioDeviceInfo.TYPE_BUILTIN_MIC to "BUILTIN_MIC",
        AudioDeviceInfo.TYPE_USB_DEVICE to "USB_DEVICE",
        AudioDeviceInfo.TYPE_USB_HEADSET to "USB_HEADSET",
        AudioDeviceInfo.TYPE_USB_ACCESSORY to "USB_ACCESSORY",
        AudioDeviceInfo.TYPE_WIRED_HEADSET to "WIRED_HEADSET",
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO to "BLUETOOTH_SCO",
        AudioDeviceInfo.TYPE_TELEPHONY to "TELEPHONY",
        AudioDeviceInfo.TYPE_BUS to "BUS",
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX to "REMOTE_SUBMIX",
        AudioDeviceInfo.TYPE_FM_TUNER to "FM_TUNER",
        AudioDeviceInfo.TYPE_HDMI to "HDMI",
        AudioDeviceInfo.TYPE_LINE_ANALOG to "LINE_ANALOG",
        AudioDeviceInfo.TYPE_LINE_DIGITAL to "LINE_DIGITAL",
    )

    fun isUsb(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
        d.type == AudioDeviceInfo.TYPE_USB_HEADSET || d.type == AudioDeviceInfo.TYPE_USB_ACCESSORY

    fun typeName(d: AudioDeviceInfo) = typeNames[d.type] ?: "type ${d.type}"

    fun encodingName(e: Int) = when (e) {
        AudioFormat.ENCODING_PCM_8BIT -> "PCM8"
        AudioFormat.ENCODING_PCM_16BIT -> "PCM16"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM24"
        AudioFormat.ENCODING_PCM_32BIT -> "PCM32"
        AudioFormat.ENCODING_PCM_FLOAT -> "FLOAT"
        else -> "enc$e"
    }

    /** Input devices, USB first, then the rest by name. */
    fun list(am: AudioManager): List<AudioDeviceInfo> =
        am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .sortedWith(compareBy({ !isUsb(it) }, { it.productName.toString() }, { it.id }))

    fun key(d: AudioDeviceInfo) = "${d.productName}|${typeName(d)}"

    fun label(d: AudioDeviceInfo) = "${if (isUsb(d)) "[USB] " else ""}${d.productName} (${typeName(d)}, id ${d.id})"

    fun describe(d: AudioDeviceInfo): String {
        val rates = d.sampleRates.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "any/unreported"
        val ch = d.channelCounts.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "unreported"
        val enc = d.encodings.takeIf { it.isNotEmpty() }?.joinToString(",") { encodingName(it) } ?: "unreported"
        return "${label(d)}\n    sample rates: $rates Hz\n    channel counts: $ch\n    encodings: $enc"
    }
}
