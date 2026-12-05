package com.hwgadget.debug

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * The phone's own mic, for a talk turn without the box (hold the button in the chat): 16 kHz mono, the speech-
 * recognition source (no AGC or noise effects the phone may add elsewhere).
 */
class PhoneMic {
    val rate = 16000
    @Volatile private var running = false
    private var thread: Thread? = null
    private val out = java.io.ByteArrayOutputStream()
    @Volatile var levelDb = -90.0
        private set
    /** Each block as it's recorded (its thread), e.g. to Live. */
    @Volatile var onPcm: ((ShortArray, Int) -> Unit)? = null

    @SuppressLint("MissingPermission")   // the caller asks for RECORD_AUDIO first
    fun start(): Boolean {
        if (running) return true
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate))
        } catch (_: Exception) { return false }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }
        synchronized(out) { out.reset() }
        running = true
        rec.startRecording()
        thread = Thread({
            val buf = ShortArray(rate / 50)
            val bytes = ByteArray(buf.size * 2)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var e = 0.0
                for (i in 0 until n) {
                    e += buf[i].toDouble() * buf[i]
                    bytes[2 * i] = buf[i].toInt().toByte()
                    bytes[2 * i + 1] = (buf[i].toInt() shr 8).toByte()
                }
                levelDb = 10 * Math.log10(e / n / (32768.0 * 32768.0) + 1e-9)
                synchronized(out) { out.write(bytes, 0, n * 2) }
                onPcm?.invoke(buf, n)
            }
            rec.stop()
            rec.release()
        }, "phone-mic").apply { start() }
        return true
    }

    /** Stops and returns what was recorded. */
    fun stop(): ShortArray {
        running = false
        thread?.join(500)
        thread = null
        levelDb = -90.0
        val b = synchronized(out) { out.toByteArray() }
        val pcm = ShortArray(b.size / 2)
        java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        return pcm
    }
}
