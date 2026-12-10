package com.hwgadget.debug

import android.os.Handler
import android.os.Looper

/** Where a reply's speech goes as it arrives: the phone (StreamPlayer) or the box's speaker (BoxSpeaker). */
interface ReplyOut {
    /** A piece of 16-bit mono PCM at rate r (any thread). */
    fun push(pcm: ShortArray, r: Int)
    /** No more pieces: play out what's queued. */
    fun finish()
    /** Silence it at once (the user talked over it). */
    fun stop()
    val stopped: Boolean
}

/**
 * A reply played on the connected box's speaker over BLE (mgcommands.h, Audio playback): start_streaming LC3 at
 * 16 kHz, whole frames written on Data within the credit of the box's latest buffer_update, then stop_streaming
 * keep once the reply is all sent (drop on stop()). The box decodes to its 16 kHz speaker path, which is also the
 * echo reference of its AEC, so the box can hear the user over its own reply.
 *
 * The same flow works from iOS over CoreBluetooth (write without response on Data, notifications on Control).
 */
class BoxSpeaker(
    private val ble: GadgetBle,
    private val onFirstAudio: () -> Unit,
    private val log: (String) -> Unit,
) : ReplyOut {
    companion object {
        const val LABEL = "Box speaker"
        const val RATE = 16000
        const val KBPS = 32
        const val FRAME_BYTES = KBPS * 10 / 8   // a 10 ms frame: 40 B at 32 kb/s
        private const val FS = RATE / 100
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile override var stopped = false
        private set

    private var enc: Lc3Encoder? = Lc3Encoder.open(RATE)
    private var pcm = ShortArray(FS * 50)
    private var pcmN = 0
    private val frames = ArrayDeque<ByteArray>()
    private var finished = false

    // Flow control, main thread: counted from this stream's start_streaming.
    private var credited = false
    private var available = 0L
    private var received = 0L
    private var written = 0L
    private var sentFirst = false
    private var stopSent = false
    private var t0 = System.nanoTime()

    init {
        if (enc == null) {
            log("box speaker: no LC3 encoder")
            stopped = true
        } else {
            ble.onStream = ::onStream
            ble.sendBytes(startStreaming())
        }
    }

    /** [stream_audio, start_streaming, count, (parameter, value)...]: codec, rate, bitrate, channels, frame size. */
    private fun startStreaming(): ByteArray {
        val b = ArrayList<Int>()
        b += listOf(Mg.CMD_STREAM_AUDIO, Mg.SA_START, 5)
        b += listOf(1, Mg.TYPE_LC3)
        b += listOf(2, RATE and 0xff, (RATE shr 8) and 0xff, (RATE shr 16) and 0xff, (RATE shr 24) and 0xff)
        b += listOf(3, KBPS and 0xff, KBPS shr 8)
        b += listOf(4, 1)
        b += listOf(5, FRAME_BYTES and 0xff, FRAME_BYTES shr 8)
        return ByteArray(b.size) { b[it].toByte() }
    }

    override fun push(pcm: ShortArray, r: Int) {
        if (stopped || pcm.isEmpty()) return
        val x = if (r == RATE) pcm else resample(pcm, r, RATE)
        synchronized(lock) {
            if (pcmN + x.size > this.pcm.size) this.pcm = this.pcm.copyOf(maxOf(this.pcm.size * 2, pcmN + x.size))
            System.arraycopy(x, 0, this.pcm, pcmN, x.size)
            pcmN += x.size
            encodeFrames()
        }
        main.post(::pump)
    }

    override fun finish() {
        synchronized(lock) {
            if (pcmN > 0) {
                // Pad the last partial frame with silence.
                val pad = (FS - pcmN % FS) % FS
                if (pcmN + pad > pcm.size) pcm = pcm.copyOf(pcmN + pad)
                for (i in 0 until pad) pcm[pcmN + i] = 0
                pcmN += pad
                encodeFrames()
            }
            finished = true
        }
        main.post(::pump)
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        synchronized(lock) {
            frames.clear()
            pcmN = 0
        }
        main.post {
            if (!stopSent) {
                stopSent = true
                ble.sendBytes(byteArrayOf(Mg.CMD_STREAM_AUDIO.toByte(), Mg.SA_STOP.toByte(), Mg.SA_DROP.toByte()))
            }
            release()
        }
    }

    /** Whole frames from the PCM collected so far (under lock). */
    private fun encodeFrames() {
        val e = enc ?: return
        var off = 0
        while (pcmN - off >= FS) {
            val f = ByteArray(FRAME_BYTES)
            if (!e.encode(pcm, off, FRAME_BYTES, f)) break
            frames.addLast(f)
            off += FS
        }
        if (off > 0) {
            System.arraycopy(pcm, off, pcm, 0, pcmN - off)
            pcmN -= off
        }
    }

    /** Writes what the credit allows: several frames per write, up to the MTU. Main thread. */
    private fun pump() {
        if (stopped || !credited) return
        val perWrite = maxOf(1, (ble.mtu - 3) / FRAME_BYTES)
        while (true) {
            val chunk: ByteArray = synchronized(lock) {
                val n = minOf(perWrite, frames.size)
                if (n == 0) null
                else if (written - received + n * FRAME_BYTES > available) null
                else ByteArray(n * FRAME_BYTES).also { out ->
                    for (i in 0 until n) System.arraycopy(frames.removeFirst(), 0, out, i * FRAME_BYTES, FRAME_BYTES)
                }
            } ?: break
            if (!ble.writeData(chunk)) {
                log("box speaker: link not ready, reply dropped")
                stopped = true
                release()
                return
            }
            written += chunk.size
            if (!sentFirst) {
                sentFirst = true
                onFirstAudio()
            }
        }
        val allSent = synchronized(lock) { finished && frames.isEmpty() }
        if (allSent && !stopSent) {
            stopSent = true
            ble.sendBytes(byteArrayOf(Mg.CMD_STREAM_AUDIO.toByte(), Mg.SA_STOP.toByte(), Mg.SA_KEEP.toByte()))
        }
    }

    /** stream_audio notifications (and stream_audio errors), main thread. */
    private fun onStream(p: ByteArray) {
        if (p.isEmpty()) return
        if ((p[0].toInt() and 0xff) == Mg.CMD_ERROR) {
            log("box speaker: the box refused the stream (" + p.joinToString(" ") { "%02x".format(it) } +
                "); check its speaker and stream_audio support")
            stopped = true
            release()
            return
        }
        if (p.size < 2) return
        when (p[1].toInt() and 0xff) {
            Mg.SA_BUFFER_UPDATE -> if (p.size >= 10) {
                if (!credited) log("box speaker: streaming (LC3 16 kHz $KBPS kb/s, buffer ${Mg.u32(p, 2)} B)")
                credited = true
                available = Mg.u32(p, 2)
                received = Mg.u32(p, 6)
                pump()
            }
            Mg.SA_STOP -> {
                // A stop before this stream's first buffer_update is the previous stream's.
                if (!credited) return
                val keep = p.size >= 3 && p[2].toInt() == Mg.SA_KEEP
                if (stopSent) {
                    if (keep) log("box speaker: played %.1f s of audio in %.1f s".format(
                        written / FRAME_BYTES / 100.0, (System.nanoTime() - t0) / 1e9))
                } else {
                    log("box speaker: the box ended the stream (${if (keep) "keep" else "drop"})")
                    stopped = true
                }
                release()
            }
            Mg.SA_REPORT_CAPS -> log("box speaker: capabilities " + p.drop(2).joinToString(" ") { "%02x".format(it) })
        }
    }

    private fun release() {
        synchronized(lock) {
            enc?.close()
            enc = null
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
