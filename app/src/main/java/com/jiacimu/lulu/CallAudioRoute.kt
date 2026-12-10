package com.jiacimu.lulu

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/** Ordinary media output and independently selected handset microphone for AI calls. */
internal class CallAudioRoute(
    private val manager: AudioManager,
    private val onRoute: (Boolean, String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var active = false
    private var forceSpeaker = false
    private var previousMode = AudioManager.MODE_NORMAL
    private val handler = Handler(Looper.getMainLooper())
    private val retryRoute = Runnable { refresh() }
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { refresh(); retrySelection() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { refresh(); retrySelection() }
    }

    fun start() {
        if (active) return
        previousMode = manager.mode
        forceSpeaker = false
        active = true
        // Never request Bluetooth SCO/HFP: it downgrades headphone playback.
        manager.mode = AudioManager.MODE_NORMAL
        manager.registerAudioDeviceCallback(callback, handler)
        refresh()
        retrySelection()
    }

    private fun retrySelection() {
        handler.removeCallbacks(retryRoute)
        handler.postDelayed(retryRoute, 750)
    }

    // Never change the system-wide microphone mute.
    fun microphone(@Suppress("UNUSED_PARAMETER") muted: Boolean) = Unit

    fun speaker(enabled: Boolean) {
        forceSpeaker = enabled
        refresh()
    }

    fun refresh() {
        if (!active) return
        runCatching {
            val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            val headphones = devices.filter { headsetPriority(it.type) < 100 }
                .minByOrNull { headsetPriority(it.type) }
            val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val desired = if (forceSpeaker) speaker else headphones ?: speaker
            preferredOutput = desired
            preferredInput = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == preferredMicrophoneType(desired?.type) }
            onRoute(desired?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                desired?.let { label(it.type) } ?: "系统媒体输出")
        }.onFailure { onError(it.message ?: "音频设备切换失败") }
    }

    fun stop() {
        if (!active) return
        active = false
        preferredOutput = null
        preferredInput = null
        handler.removeCallbacks(retryRoute)
        manager.unregisterAudioDeviceCallback(callback)
        if (manager.mode == AudioManager.MODE_NORMAL) manager.mode = previousMode
    }

    companion object {
        @Volatile var preferredOutput: AudioDeviceInfo? = null
            private set
        @Volatile var preferredInput: AudioDeviceInfo? = null
            private set

        fun preferredMicrophoneType(@Suppress("UNUSED_PARAMETER") outputType: Int?): Int =
            AudioDeviceInfo.TYPE_BUILTIN_MIC

        fun headsetPriority(type: Int): Int = when (type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> 0
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> 1
            AudioDeviceInfo.TYPE_HEARING_AID -> 2
            else -> 100
        }
        private fun label(type: Int): String = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "扬声器"
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙耳机"
            AudioDeviceInfo.TYPE_HEARING_AID -> "助听设备"
            else -> "耳机"
        }
    }
}
