package com.hwgadget.debug

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue
import android.media.AudioFormat as AF

/**
 * Plays speech as it arrives: push() pieces (any thread), finish() when there are no more; the output starts with
 * the first piece. stop() silences it at once (the user talked over it). One per reply.
 */
class StreamPlayer(private val device: AudioDeviceInfo?, private val onFirstAudio: () -> Unit) : ReplyOut {
    private val q = LinkedBlockingQueue<ShortArray>()
    private val end = ShortArray(0)
    @Volatile override var stopped = false
        private set
    private var track: AudioTrack? = null
    private var rate = 0
    private var thread: Thread? = null

    @Synchronized
    override fun push(pcm: ShortArray, r: Int) {
        if (stopped || pcm.isEmpty()) return
        if (track == null) open(r)
        q.put(if (r == rate) pcm else resample(pcm, r, rate))
    }

    override fun finish() {
        q.put(end)
    }

    @Synchronized
    override fun stop() {
        stopped = true
        q.clear()
        q.put(end)
        track?.let {
            try {
                it.pause()
                it.flush()
            } catch (_: IllegalStateException) {}
        }
    }

    private fun open(r: Int) {
        rate = r
        val min = AudioTrack.getMinBufferSize(r, AF.CHANNEL_OUT_MONO, AF.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AF.Builder().setEncoding(AF.ENCODING_PCM_16BIT).setSampleRate(r)
                .setChannelMask(AF.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, r * 2 / 5))   // 200 ms
            .build()
        if (device != null) t.preferredDevice = device
        track = t
        thread = Thread({ writeLoop(t) }, "tts-out").apply { start() }
    }

    private fun writeLoop(t: AudioTrack) {
        var written = 0L
        var started = false
        try {
            while (true) {
                val pcm = q.take()
                if (pcm === end || stopped) break
                if (!started) {
                    t.play()
                    started = true
                    onFirstAudio()
                }
                var off = 0
                while (off < pcm.size && !stopped) {
                    val w = t.write(pcm, off, pcm.size - off)
                    if (w <= 0) break
                    off += w
                }
                written += off
            }
            // Let the last of it play out.
            val until = System.nanoTime() + 3_000_000_000L
            while (!stopped && started && t.playbackHeadPosition < written && System.nanoTime() < until) Thread.sleep(20)
        } catch (_: Exception) {
        } finally {
            try { t.stop() } catch (_: IllegalStateException) {}
            t.release()
        }
    }

    private fun resample(x: ShortArray, from: Int, to: Int): ShortArray {
        val n = (x.size.toLong() * to / from).toInt()
        return ShortArray(n) { i ->
            val p = i.toDouble() * from / to
            val k = p.toInt().coerceAtMost(x.size - 1)
            val f = p - k
            val b = x[(k + 1).coerceAtMost(x.size - 1)]
            (x[k] * (1 - f) + b * f).toInt().toShort()
        }
    }
}
