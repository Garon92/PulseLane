package cz.garon.pulselane

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import cz.garon.pulselane.core.SyncOffsets

/**
 * Task 8.11: the sync offsets in the "settings" preferences, and the output that plays media now. Without stored offsets
 * the single calibration of older versions ([OLD_KEY]) becomes every output's audio offset with no input offset.
 */
internal object SyncSettings {
    const val OLD_KEY = "calibration_ms"
    private const val PREFERENCES = "settings"

    /** An output's key for [SyncOffsets] and the string of its name for the settings, filled with the device's [product] name if any. */
    data class Output(val key: String, val name: Int, val product: String = "") {
        fun label(context: Context): String = if (product.isEmpty()) context.getString(name) else context.getString(name, product)
    }

    val SPEAKER = Output(SyncOffsets.SPEAKER, R.string.output_speaker)

    fun read(context: Context): SyncOffsets {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val entries = preferences.all.filter { (key, value) ->
            value is Int && (key.startsWith(SyncOffsets.AUDIO_PREFIX) || key == SyncOffsets.FALLBACK || key == SyncOffsets.INPUT)
        }.mapValues { it.value as Int }
        val old = if (preferences.contains(OLD_KEY)) preferences.getInt(OLD_KEY, 0) else null
        return SyncOffsets.fromEntries(entries, old)
    }

    fun write(context: Context, offsets: SyncOffsets) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().apply {
            for ((key, value) in offsets.toEntries()) putInt(key, value)
        }.apply()
    }

    /**
     * The output the game's music plays through now. From Android 13 the system says where it would go, also when earbuds
     * are connected but the sound was moved to the phone, or two outputs are plugged in (review of 30. 11. 2026: after a
     * pause the order below guessed wrong there). Before that, or when the system names no output of this list: a
     * Bluetooth device, else USB, wired, HDMI or a hearing aid, else the speaker.
     */
    fun currentOutput(context: Context): Output {
        val manager = context.getSystemService(AudioManager::class.java) ?: return SPEAKER
        if (Build.VERSION.SDK_INT >= 33) runCatching { manager.getAudioDevicesForAttributes(GAME_AUDIO) }.getOrNull()
            ?.firstNotNullOfOrNull { of(it) }?.let { return it }
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { of(it) }
        return PRIORITY.firstNotNullOfOrNull { kind -> outputs.firstOrNull { kindOf(it.key) == kind } } ?: SPEAKER
    }

    /** The output a device is, or null for one media does not play through (earpiece, telephony, buses). */
    fun of(device: AudioDeviceInfo): Output? {
        val product = device.productName?.toString()?.trim().orEmpty()
        return when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER ->
                Output(SyncOffsets.bluetooth(device.address, product), if (product.isEmpty()) R.string.output_bluetooth else R.string.output_bluetooth_named, product)
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> Output(SyncOffsets.USB, R.string.output_usb)
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> Output(SyncOffsets.WIRED, R.string.output_wired)
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC -> Output(SyncOffsets.HDMI, R.string.output_hdmi)
            AudioDeviceInfo.TYPE_HEARING_AID -> Output(SyncOffsets.HEARING_AID, R.string.output_hearing_aid)
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> SPEAKER
            else -> null
        }
    }

    /** What the game's track plays as (GuardedPcmAudioTrackPlayer): the system routes it like media. */
    internal val GAME_AUDIO: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val PRIORITY = listOf("bluetooth", SyncOffsets.USB, SyncOffsets.WIRED, SyncOffsets.HDMI, SyncOffsets.HEARING_AID, SyncOffsets.SPEAKER)
    private fun kindOf(key: String) = key.substringBefore(':')
}
