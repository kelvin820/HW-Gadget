// PC check of voiceprint enrollment (Voices.kt) on the desktop JVM: speechOnly + embed on WAVs, compared with
// reference embeddings (cos). Run with tools/voice-test.sh <model dir> <wav> [<ref .bin>] ...
package com.w2n.demo

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Voices.save writes through the app's Wav (Capture.kt, Android); not used here. */
object Wav { fun write(f: File, pcm: ShortArray, rate: Int) {} }

fun readWav16(f: File): ShortArray {
    val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    var p = 12
    while (p + 8 <= b.limit()) {
        val id = String(ByteArray(4) { b.get(p + it) }); val n = b.getInt(p + 4)
        if (id == "data") return ShortArray(n / 2) { b.getShort(p + 8 + it * 2) }
        p += 8 + n + (n and 1)
    }
    error("no data chunk in $f")
}

fun main(args: Array<String>) {
    val dir = File(args[0])
    var i = 1
    while (i < args.size) {
        val wav = File(args[i]); val ref = args.getOrNull(i + 1)?.takeIf { it.endsWith(".bin") }
        val pcm = readWav16(wav)
        val sp = Voices.speechOnly(pcm)
        val t0 = System.nanoTime()
        val e = Voices.embed(dir, sp, 4)
        val ms = (System.nanoTime() - t0) / 1_000_000
        print("%s: %.1f s -> %.1f s speech, embed %d ms".format(wav.name, pcm.size / 16000.0, sp.size / 16000.0, ms))
        if (ref != null) print(", cos to ${File(ref).name} %.4f".format(Voices.cos(e, Voices.readEmb(File(ref)))))
        println()
        File(wav.path + ".emb.bin").writeBytes(ByteBuffer.allocate(e.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { asFloatBuffer().put(e) }.array())
        i += if (ref != null) 2 else 1
    }
}
