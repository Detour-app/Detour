package com.jellemax.detour.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * The Android side of [CommsAudioGate]: audio focus, `MODE_IN_COMMUNICATION`
 * (hardware echo cancellation for the `VOICE_COMMUNICATION` mic) and the
 * speaker route, taken for one stretch of voice and handed back after it.
 * Focus is `GAIN_TRANSIENT_MAY_DUCK`: a convoy voice is a short burst, so
 * the rider's music ducks under it instead of pausing.
 */
internal class CommsAudioRoute(private val manager: AudioManager) {

    private var previousMode = AudioManager.MODE_NORMAL
    private var previousSpeakerphone = false
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .build()

    fun acquire() {
        previousMode = manager.mode
        @Suppress("DEPRECATION")
        previousSpeakerphone = manager.isSpeakerphoneOn
        manager.requestAudioFocus(focusRequest)
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        routeToSpeaker()
    }

    fun release() {
        clearSpeakerRoute()
        manager.mode = previousMode
        manager.abandonAudioFocusRequest(focusRequest)
    }

    /**
     * MODE_IN_COMMUNICATION defaults playback to the earpiece — the same
     * route a phone call to your head uses, which in a car sounds muted to
     * the point of useless. PTT is a speakerphone feature, so move it to the
     * built-in speaker, but only when the earpiece is what we'd otherwise
     * get: if a headset or car audio (Bluetooth/wired/USB) is the current
     * communication device, that's where the driver wants convoy voices.
     */
    private fun routeToSpeaker() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (manager.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return
            manager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { manager.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION")
            if (manager.isBluetoothScoOn || manager.isBluetoothA2dpOn || manager.isWiredHeadsetOn) return
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn = true
        }
    }

    private fun clearSpeakerRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn = previousSpeakerphone
        }
    }
}
