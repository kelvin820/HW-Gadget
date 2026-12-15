package com.w2n.demo

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Enrolled target voices. MeanVC2's DiT is conditioned only on a 256-d speaker embedding (no reference audio), so
 * a user's own voice is just that embedding, computed from their normal speech by the model's speaker encoder
 * (WavLM-large + ECAPA-TDNN, exported by model-export/export_spk.py as spk_enc.onnx, MatMuls int8).
 *
 * On disk, files/voices/<id>.bin (256 float32 LE), <id>.wav (the speech it came from, 16 kHz) and <id>.txt (name).
 */
class Voices(private val dir: File) {
    class Voice(val id: String, val name: String, val emb: FloatArray, val seconds: Double)

    fun list(): List<Voice> = (dir.listFiles { f -> f.name.endsWith(".bin") } ?: emptyArray())
        .sortedBy { it.name }
        .mapNotNull { b ->
            val id = b.name.removeSuffix(".bin")
            runCatching {
                val name = File(dir, "$id.txt").takeIf { it.isFile }?.readText()?.trim() ?: id
                val wav = File(dir, "$id.wav")
                Voice(id, name, readEmb(b), if (wav.isFile) (wav.length() - 44) / 32000.0 else 0.0)
            }.getOrNull()
        }

    fun save(name: String, emb: FloatArray, pcm: ShortArray): Voice {
        dir.mkdirs()
        val id = "v" + System.currentTimeMillis()
        File(dir, "$id.bin").writeBytes(ByteBuffer.allocate(emb.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            .apply { asFloatBuffer().put(emb) }.array())
        Wav.write(File(dir, "$id.wav"), pcm, 16000)
        File(dir, "$id.txt").writeText(name)
        return Voice(id, name, emb, pcm.size / 16000.0)
    }

    fun delete(id: String) { for (e in listOf("bin", "wav", "txt")) File(dir, "$id.$e").delete() }

    companion object {
        const val ENCODER = "spk_enc.onnx"

        /** Enough speech for a stable voiceprint: 3-5 s clips of one speaker only agree to cos 0.45-0.73. */
        const val TARGET_S = 25.0
        const val MIN_S = 12.0

        fun readEmb(f: File): FloatArray {
            val b = f.readBytes()
            return FloatArray(b.size / 4).also { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
        }

        fun cos(a: FloatArray, b: FloatArray): Double {
            var ab = 0.0; var aa = 0.0; var bb = 0.0
            for (i in a.indices) { ab += a[i] * b[i]; aa += a[i] * a[i]; bb += b[i] * b[i] }
            return ab / Math.sqrt(aa * bb + 1e-12)
        }

        /**
         * Speech only: 20 ms frames more than 35 dB under the loud end (95th percentile) are pauses, dropped with
         * 100 ms of hangover kept, so the long silences between button presses don't dilute the pooling.
         */
        fun speechOnly(pcm: ShortArray): ShortArray {
            val n = 320
            val frames = pcm.size / n
            if (frames < 10) return pcm
            val db = DoubleArray(frames) { f ->
                var s = 0.0
                for (i in f * n until (f + 1) * n) s += pcm[i].toDouble() * pcm[i]
                10 * Math.log10(s / n / (32768.0 * 32768.0) + 1e-12)
            }
            val gate = db.sorted()[(frames * 0.95).toInt().coerceAtMost(frames - 1)] - 35.0
            val keep = BooleanArray(frames)
            var hang = 0
            for (f in 0 until frames) {
                if (db[f] > gate) hang = 5
                if (hang > 0) { keep[f] = true; hang-- }
            }
            val out = ShortArray(keep.count { it } * n)
            var k = 0
            for (f in 0 until frames) if (keep[f]) { System.arraycopy(pcm, f * n, out, k, n); k += n }
            return out
        }

        /**
         * The voiceprint of 16 kHz speech. Loads the encoder (~390 MB, a few seconds), runs it once, frees it:
         * it is needed only at enrollment. At most 40 s is used (more doesn't change the embedding, only the time).
         */
        fun embed(modelDir: File, pcm: ShortArray, threads: Int): FloatArray {
            val env = OrtEnvironment.getEnvironment()
            val o = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val x = pcm.copyOf(minOf(pcm.size, 16000 * 40))
            val wav = FloatArray(x.size) { x[it] / 32767f }
            env.createSession(File(modelDir, ENCODER).absolutePath, o).use { s ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(wav), longArrayOf(1, wav.size.toLong())).use { t ->
                    s.run(mapOf("wav" to t)).use { r ->
                        val fb = (r.get(0) as OnnxTensor).floatBuffer
                        return FloatArray(fb.remaining()).also { fb.get(it) }
                    }
                }
            }
        }
    }
}
