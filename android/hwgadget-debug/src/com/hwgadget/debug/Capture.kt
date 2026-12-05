package com.hwgadget.debug

import com.musegadgets.lc3.Lc3Decoder
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * One push-to-talk utterance as it arrives: Data notifications (whole LC3 frames, back to back) decoded to 16-bit
 * PCM. Data before button_down is dropped (pre-roll rule, mgcommands.h); a turn ends at stop_mic.
 */
class Capture(val fmt: AudioFormat) {
    private val decoder: Lc3Decoder? =
        if (fmt.type == Mg.TYPE_LC3 && fmt.rate == 16000 && fmt.channels == 1) Lc3Decoder(fmt.frameUs, fmt.rate) else null
    private val frameSamples = if (fmt.frameUs > 0) fmt.rate * fmt.frameUs / 1_000_000 else 160
    private var pcm = ShortArray(fmt.rate * 10)
    private var n = 0
    private val frame = ShortArray(frameSamples)
    val t0 = System.nanoTime()
    var frames = 0
        private set
    var bytes = 0
        private set
    var badNotifications = 0
        private set
    /** The latest frame's level, dBFS. */
    @Volatile var levelDb = -90.0
        private set
    @Volatile var peakDb = -90.0
        private set

    val decodable get() = decoder != null
    val seconds get() = n.toDouble() / fmt.rate

    @Synchronized
    fun feed(payload: ByteArray) {
        bytes += payload.size
        val dec = decoder ?: return
        val fb = fmt.frameBytes
        if (fb <= 0 || payload.size % fb != 0) {
            badNotifications++
            return
        }
        var off = 0
        while (off < payload.size) {
            if (!dec.decode(payload, off, fb, frame, 0)) dec.conceal(frame, 0)
            append(frame)
            off += fb
            frames++
        }
    }

    private fun append(f: ShortArray) {
        if (n + f.size > pcm.size) pcm = pcm.copyOf(max(pcm.size * 2, n + f.size))
        System.arraycopy(f, 0, pcm, n, f.size)
        n += f.size
        var sum = 0.0
        var peak = 0
        for (s in f) {
            sum += s.toDouble() * s
            val a = kotlin.math.abs(s.toInt())
            if (a > peak) peak = a
        }
        levelDb = dbfs(sqrt(sum / f.size))
        peakDb = max(peakDb, dbfs(peak.toDouble()))
    }

    @Synchronized
    fun samples(): ShortArray = pcm.copyOf(n)

    companion object {
        fun dbfs(v: Double) = if (v < 1) -90.0 else 20 * log10(v / 32768.0)
    }
}

/** A finished utterance on disk: a 16-bit mono WAV in the app's files, with what the board sent. */
class Recording(val file: File, val rate: Int, val samples: Int, val format: String, val wallSeconds: Double,
                val frames: Int, val peakDb: Double, val micGain: Int) {
    val seconds get() = samples.toDouble() / rate

    fun label() = "%s  %.2f s  %s  gain %d  peak %.1f dBFS%s".format(
        file.nameWithoutExtension.removePrefix("ptt_"), seconds, format, micGain, peakDb,
        if (wallSeconds > seconds + 0.25) "  (late: %.2f s wall)".format(wallSeconds) else "")

    fun pcm(): ShortArray = Wav.read(file)
}

object Wav {
    fun write(file: File, pcm: ShortArray, rate: Int) {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { f ->
            f.setLength(0)
            val dataBytes = pcm.size * 2
            val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
                .putShort(2).putShort(16)
            h.put("data".toByteArray()).putInt(dataBytes)
            f.write(h.array())
            val b = java.nio.ByteBuffer.allocate(dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.asShortBuffer().put(pcm)
            f.write(b.array())
        }
    }

    /** The samples of a WAV this app wrote (44-byte header, 16-bit mono). */
    fun read(file: File): ShortArray {
        val all = file.readBytes()
        if (all.size <= 44) return ShortArray(0)
        val b = java.nio.ByteBuffer.wrap(all, 44, all.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val out = ShortArray((all.size - 44) / 2)
        b.asShortBuffer().get(out)
        return out
    }

    fun rate(file: File): Int {
        val h = ByteArray(28)
        file.inputStream().use { it.read(h) }
        return java.nio.ByteBuffer.wrap(h, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
    }
}
