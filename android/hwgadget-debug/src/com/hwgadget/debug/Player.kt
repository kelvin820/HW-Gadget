package com.hwgadget.debug

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat as AF
import android.media.AudioManager
import android.media.AudioTrack

/** Plays a recording on the output the user picked: phone speaker, wired headphones or Bluetooth (A2DP). */
class Player(ctx: Context) {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var track: AudioTrack? = null

    data class Output(val label: String, val device: AudioDeviceInfo?)

    /** Outputs that can play media now; first the system's own choice. */
    fun outputs(): List<Output> {
        val out = mutableListOf(Output("System default", null))
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val kind = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headphones"
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth (A2DP)"
                AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Audio"
                else -> null
            } ?: continue
            val name = d.productName?.toString()?.takeIf { it.isNotBlank() && it != android.os.Build.MODEL }
            out.add(Output(if (name != null) "$kind: $name" else kind, d))
        }
        return out.distinctBy { it.label }
    }

    /** Plays pcm (16-bit mono at rate) from the start; onProgress gets 0..1 on the main thread via the caller. */
    fun play(pcm: ShortArray, rate: Int, output: AudioDeviceInfo?): AudioTrack? {
        stop()
        if (pcm.isEmpty()) return null
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AF.Builder().setEncoding(AF.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AF.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        t.write(pcm, 0, pcm.size)
        if (output != null) t.preferredDevice = output
        t.play()
        track = t
        return t
    }

    fun stop() {
        track?.let {
            try {
                it.stop()
            } catch (_: IllegalStateException) {
            }
            it.release()
        }
        track = null
    }
}
