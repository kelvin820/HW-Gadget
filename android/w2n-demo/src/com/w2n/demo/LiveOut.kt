package com.w2n.demo

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue
import android.media.AudioFormat as AF

/**
 * The live mode's player: converted audio pieces as the engine makes them (any thread), played at once on a
 * streaming AudioTrack. Playback starts after `preroll` ms are queued, so the engine's bursts (one per 40 ms
 * chunk) don't run it dry; an underrun just plays silence and carries on. One per take: finish() then it ends.
 */
class LiveOut(device: AudioDeviceInfo?, call: Boolean, private val preroll: Int = 1600,
              private val onFirst: () -> Unit = {}) {
    private val q = LinkedBlockingQueue<ShortArray>()
    private val end = ShortArray(0)
    @Volatile private var stopped = false
    private val track: AudioTrack
    private val thread: Thread

    init {
        val min = AudioTrack.getMinBufferSize(16000, AF.CHANNEL_OUT_MONO, AF.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                // A Bluetooth headset recording over its call link plays back on that link too.
                .setUsage(if (call) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AF.Builder().setEncoding(AF.ENCODING_PCM_16BIT).setSampleRate(16000)
                .setChannelMask(AF.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(min, 16000 * 2 / 5))
            .build()
        if (device != null && !call) track.preferredDevice = device
        thread = Thread({ loop() }, "w2n-live-out").apply { start() }
    }

    fun push(pcm: ShortArray) { if (!stopped && pcm.isNotEmpty()) q.put(pcm) }
    fun finish() { q.put(end) }
    fun stop() { stopped = true; q.clear(); q.put(end) }

    private fun loop() {
        val pending = ArrayList<ShortArray>()
        var queued = 0
        var started = false
        var written = 0L
        try {
            while (true) {
                val p = q.take()
                if (p === end || stopped) break
                if (!started) {
                    pending.add(p); queued += p.size
                    if (queued < preroll) continue
                    track.play(); started = true; onFirst()
                    for (x in pending) { track.write(x, 0, x.size); written += x.size }
                    pending.clear()
                } else {
                    track.write(p, 0, p.size); written += p.size
                }
            }
            if (!started && pending.isNotEmpty() && !stopped) {
                track.play(); started = true; onFirst()
                for (x in pending) { track.write(x, 0, x.size); written += x.size }
            }
            val until = System.nanoTime() + 3_000_000_000L
            while (!stopped && started && track.playbackHeadPosition < written && System.nanoTime() < until) Thread.sleep(20)
        } catch (_: Exception) {
        } finally {
            try { track.stop() } catch (_: IllegalStateException) {}
            track.release()
        }
    }
}
