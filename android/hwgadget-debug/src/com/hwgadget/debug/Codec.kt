package com.hwgadget.debug

/** A native decoder (jni/mgcodec.c) for one stream: SBC, or LC3 10 ms at 16 or 24 kHz. close() when done. */
class Codec private constructor(private var handle: Long, val type: Int, val rate: Int) : AutoCloseable {
    /** Samples one LC3 frame decodes to; SBC frames decode to 128 at the board's settings. */
    val frameSamples = if (type == Mg.TYPE_LC3) rate / 100 else 128

    /** Decodes in[off, off+len) into out; returns samples, or -1. LC3: one frame (len 0 conceals). */
    fun decode(input: ByteArray?, off: Int, len: Int, out: ShortArray): Int =
        if (handle == 0L) -1 else nativeDecode(handle, input, off, len, out)

    override fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0
    }

    companion object {
        init {
            System.loadLibrary("mgcodec")
        }

        /** A decoder for fmt, or null when it isn't one this app decodes. */
        fun open(fmt: AudioFormat): Codec? {
            if (fmt.channels != 1) return null
            if (fmt.type == Mg.TYPE_LC3 && (fmt.frameUs != 10000 || fmt.rate !in listOf(16000, 24000))) return null
            if (fmt.type != Mg.TYPE_LC3 && fmt.type != Mg.TYPE_SBC) return null
            val h = nativeOpen(fmt.type, fmt.rate, fmt.frameUs)
            return if (h == 0L) null else Codec(h, fmt.type, fmt.rate)
        }

        @JvmStatic private external fun nativeOpen(type: Int, rate: Int, frameUs: Int): Long
        @JvmStatic private external fun nativeClose(h: Long)
        @JvmStatic private external fun nativeDecode(h: Long, input: ByteArray?, off: Int, len: Int, out: ShortArray): Int
    }
}

/** A native LC3 encoder (jni/mgcodec.c): 10 ms mono frames at rate (16000 or 24000). close() when done. */
class Lc3Encoder private constructor(private var handle: Long, val rate: Int) : AutoCloseable {
    val frameSamples = rate / 100

    /** pcm[off, off + frameSamples) -> out[0, nbytes); false on bad arguments. */
    fun encode(pcm: ShortArray, off: Int, nbytes: Int, out: ByteArray): Boolean =
        handle != 0L && nativeEncode(handle, pcm, off, nbytes, out) == 0

    override fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0
    }

    companion object {
        init {
            System.loadLibrary("mgcodec")
        }

        fun open(rate: Int): Lc3Encoder? = nativeOpen(rate).let { if (it == 0L) null else Lc3Encoder(it, rate) }

        @JvmStatic private external fun nativeOpen(rate: Int): Long
        @JvmStatic private external fun nativeClose(h: Long)
        @JvmStatic private external fun nativeEncode(h: Long, pcm: ShortArray, off: Int, nbytes: Int, out: ByteArray): Int
    }
}
