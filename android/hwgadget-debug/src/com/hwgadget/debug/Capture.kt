package com.hwgadget.debug

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * One utterance as it arrives (a live push-to-talk turn) or as one block (an offline clip): SBC or LC3 frames
 * decoded to 16-bit PCM by the native codec. Live Data before button_down is dropped (the pre-roll rule,
 * mgcommands.h); a live turn ends at stop_mic. close() frees the decoder.
 */
class Capture(val fmt: AudioFormat) : AutoCloseable {
    private val codec: Codec? = Codec.open(fmt)
    private var pcm = ShortArray(fmt.rate * 10)
    private var n = 0
    private val frame = ShortArray(4096)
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
    /** Each decoded block as it comes (live monitoring), on the thread that fed it. */
    var onPcm: ((ShortArray, Int) -> Unit)? = null

    val decodable get() = codec != null
    val seconds get() = n.toDouble() / fmt.rate

    @Synchronized
    fun feed(payload: ByteArray, off: Int = 0, len: Int = payload.size) {
        bytes += len
        val c = codec ?: return
        if (c.type == Mg.TYPE_LC3) {
            val fb = fmt.frameBytes
            if (fb <= 0 || len % fb != 0) {
                badNotifications++
                return
            }
            var o = off
            while (o < off + len) {
                var got = c.decode(payload, o, fb, frame)
                if (got < 0) got = c.decode(null, 0, 0, frame)   // conceal
                if (got > 0) append(frame, got)
                o += fb
                frames++
            }
        } else {
            val got = c.decode(payload, off, len, frame)
            if (got < 0) badNotifications++ else if (got > 0) {
                append(frame, got)
                frames += got / c.frameSamples
            }
        }
    }

    /** A whole stored clip: SBC frames may cross the chunk boundaries the device sent, so it decodes in one go. */
    fun feedAll(all: ByteArray) {
        val c = codec ?: return
        if (c.type == Mg.TYPE_LC3) {
            feed(all, 0, all.size - all.size % maxOf(1, fmt.frameBytes))
            return
        }
        // SBC frames are 20 bytes or more: room for every frame the clip can hold, decoded in one call.
        val out = ShortArray((all.size / 20 + 1) * c.frameSamples)
        val got = c.decode(all, 0, all.size, out)
        bytes += all.size
        if (got < 0) badNotifications++ else if (got > 0) {
            synchronized(this) { append(out, got) }
            frames += got / c.frameSamples
        }
    }

    private fun append(f: ShortArray, count: Int) {
        if (n + count > pcm.size) pcm = pcm.copyOf(max(pcm.size * 2, n + count))
        System.arraycopy(f, 0, pcm, n, count)
        n += count
        var sum = 0.0
        var peak = 0
        for (i in 0 until count) {
            val s = f[i]
            sum += s.toDouble() * s
            val a = kotlin.math.abs(s.toInt())
            if (a > peak) peak = a
        }
        levelDb = dbfs(sqrt(sum / count))
        peakDb = max(peakDb, dbfs(peak.toDouble()))
        onPcm?.invoke(f, count)
    }

    @Synchronized
    fun samples(): ShortArray = pcm.copyOf(n)

    @Synchronized
    override fun close() {
        codec?.close()
    }

    companion object {
        fun dbfs(v: Double) = if (v < 1) -90.0 else 20 * log10(v / 32768.0)

        fun peakDbOf(pcm: ShortArray): Double {
            var p = 0
            for (v in pcm) p = maxOf(p, kotlin.math.abs(v.toInt()))
            return dbfs(p.toDouble())
        }
    }
}

/**
 * Passes a stream on `hold` samples late, so its end can be dropped: whatever is still held when the stream stops
 * is never sent (Live drops the box's button click this way). push may run on any one thread at a time.
 */
class TailHold(private val hold: Int, private val out: (ShortArray, Int) -> Unit) {
    private var buf = ShortArray(hold + 4096)
    private var n = 0

    @Synchronized
    fun push(pcm: ShortArray, k: Int) {
        if (n + k > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + k))
        System.arraycopy(pcm, 0, buf, n, k)
        n += k
        val send = n - hold
        if (send <= 0) return
        out(buf.copyOf(send), send)
        System.arraycopy(buf, send, buf, 0, hold)
        n = hold
    }
}

/** A finished utterance on disk: a 16-bit mono WAV in the app's files, with what the board sent. */
class Recording(val file: File, val rate: Int, val samples: Int, val format: String, val wallSeconds: Double,
                val frames: Int, val peakDb: Double, val micGain: Int, val offline: Boolean = false) {
    val seconds get() = samples.toDouble() / rate

    fun label() = "%s%s  %.2f s  %s  gain %d  peak %.1f dBFS%s".format(
        if (offline) "[offline] " else "", file.nameWithoutExtension.removePrefix("ptt_").removePrefix("clip_"),
        seconds, format, micGain, peakDb,
        if (!offline && wallSeconds > seconds + 0.25) "  (late: %.2f s wall)".format(wallSeconds) else "")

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
