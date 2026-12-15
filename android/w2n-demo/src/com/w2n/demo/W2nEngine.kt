package com.w2n.demo

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.floor
import kotlin.math.min

/**
 * Whisper -> the user's voice on the phone: MeanVC2 40 ms with the c3 content encoder, as four ONNX models
 * (w2n/meanvc2/export/export_onnx.py). This is a line-by-line port of export/verify_onnx.py's Engine.convert,
 * which matches the PyTorch chain to ~0.3 %:
 *
 *   frontend  pcm (int16 scale) -> kaldi fbank [T,80]
 *   asr       11-frame windows, stride 8, streaming caches -> BN [2/window, 256]
 *   (BN x4 linear upsample, align_corners) -> cond [4T', 256]
 *   dit       chunks of 4 frames + 4 look-ahead, 3 mean-flow steps each, 8-frame KV cache -> mel
 *   vocoder   Vocos with ISTFT in the graph -> 16 kHz wav
 *
 * The target voice is [spk]: spk.bin (the developer's free.wav embedding) unless an enrolled voiceprint was set
 * (see Voices.kt). Not thread-safe: one convert at a time.
 */
class W2nEngine private constructor(dir: File, threads: Int, spin: Boolean) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val fe: OrtSession
    private val asr: OrtSession
    private val dit: OrtSession
    private val voc: OrtSession
    /** spk.bin: the voice the model ships with. */
    val defaultSpk: FloatArray
    /** The target voice (256-d speaker embedding) for the next convert / Stream: defaultSpk or an enrolled one. */
    @Volatile var spk: FloatArray
    val meta = JSONObject(File(dir, "meta.json").readText())
    private val win = meta.getInt("bn_window")
    private val stride = meta.getInt("bn_stride")
    private val offInit = meta.getInt("offset_init")
    private val offStep = meta.getInt("offset_step")
    private val reqCache = meta.getInt("req_cache")
    private val chunk = meta.getInt("chunk_size")
    private val block = meta.getInt("block_size")
    private val steps = meta.getInt("steps")
    private val depth = meta.getInt("dit_depth")
    private val heads = meta.getInt("dit_heads")
    private val headDim = meta.getInt("dit_head_dim")
    private val up = meta.getInt("bn_upsample")
    val label: String = "MeanVC2 40ms · " + meta.optString("asr", "?")

    init {
        val o = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Live mode calls the four models in turn: spinning pools would fight each other for the cores.
            addConfigEntry("session.intra_op.allow_spinning", if (spin) "1" else "0")
        }
        fun s(n: String) = env.createSession(File(dir, n).absolutePath, o)
        fe = s("frontend.onnx"); asr = s("asr.onnx"); dit = s("dit.onnx"); voc = s("vocoder.onnx")
        val b = File(dir, "spk.bin").readBytes()
        defaultSpk = FloatArray(b.size / 4).also { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
        spk = defaultSpk
    }

    class Timing(var fbank: Long = 0, var asr: Long = 0, var dit: Long = 0, var voc: Long = 0) {
        val totalMs get() = (fbank + asr + dit + voc) / 1_000_000
        override fun toString() = "fbank %d · asr %d · dit %d · voc %d ms".format(
            fbank / 1_000_000, asr / 1_000_000, dit / 1_000_000, voc / 1_000_000)
    }

    private fun f(data: FloatArray, vararg shape: Long) = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
    private fun i64(v: Long) = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(v)), longArrayOf())

    private fun OrtSession.Result.floats(i: Int): FloatArray {
        val fb = (get(i) as OnnxTensor).floatBuffer
        return FloatArray(fb.remaining()).also { fb.get(it) }
    }

    /**
     * 16 kHz mono in (any level; the caller normalizes), the converted 16 kHz audio out (unnormalized, float).
     * progress gets 0..1 now and then, on this thread; seed fixes the flow-matching noise, or noiseIn gives it
     * ([frames x 80], for checking against export/verify_onnx.py).
     */
    fun convert(pcm: ShortArray, timing: Timing = Timing(), seed: Long = 0, noiseIn: FloatArray? = null,
                progress: (Float) -> Unit = {}): FloatArray {
        if (pcm.size < 400 + stride * 160) return FloatArray(0)
        // ---- fbank (load16 gives s/32768, then x32767)
        var t0 = System.nanoTime()
        val x = FloatArray(pcm.size) { pcm[it] * (32767f / 32768f) }
        val fb = f(x, x.size.toLong()).use { inp -> fe.run(mapOf("pcm" to inp)).use { it.floats(0) } }
        val T = fb.size / 80
        timing.fbank = System.nanoTime() - t0

        // ---- content encoder, window by window with its caches
        t0 = System.nanoTime()
        var att = FloatArray(6 * 4 * reqCache * 128)
        var cnn = FloatArray(6 * 1 * 256 * 8)
        val bn = ArrayList<FloatArray>()
        var off = offInit.toLong()
        var i = 0
        while (i + win <= T) {
            val xs = fb.copyOfRange(i * 80, (i + win) * 80)
            f(xs, 1, win.toLong(), 80).use { a ->
                i64(off).use { b ->
                    i64(reqCache.toLong()).use { c ->
                        f(att, 6, 4, reqCache.toLong(), 128).use { d ->
                            f(cnn, 6, 1, 256, 8).use { e ->
                                asr.run(mapOf("xs" to a, "offset" to b, "req_cache" to c, "att_cache" to d, "cnn_cache" to e)).use { r ->
                                    val o = r.floats(0)
                                    for (k in 0 until o.size / 256) bn.add(o.copyOfRange(k * 256, (k + 1) * 256))
                                    att = r.floats(1); cnn = r.floats(2)
                                }
                            }
                        }
                    }
                }
            }
            off += offStep; i += stride
        }
        timing.asr = System.nanoTime() - t0
        progress(0.1f)

        // ---- BN x4, linear, align_corners=True
        t0 = System.nanoTime()
        val nb = bn.size
        val n = nb * up
        val cond = FloatArray(n * 256)
        for (j in 0 until n) {
            val pos = if (n == 1 || nb == 1) 0.0 else j.toDouble() * (nb - 1) / (n - 1)
            val i0 = floor(pos).toInt(); val i1 = min(i0 + 1, nb - 1); val w = (pos - i0).toFloat()
            val a = bn[i0]; val b = bn[i1]
            for (k in 0 until 256) cond[j * 256 + k] = a[k] * (1 - w) + b[k] * w
        }

        // ---- DiT, chunk by chunk (mean flows, `steps` steps from t=1 to 0)
        val rnd = java.util.Random(seed)
        val noise = noiseIn?.takeIf { it.size >= n * 80 } ?: FloatArray(n * 80) { rnd.nextGaussian().toFloat() }
        val ts = FloatArray(steps + 1) { 1f - it.toFloat() / steps }
        var kc = FloatArray(0); var vc = FloatArray(0); var p = 0L
        val mel = FloatArray(n * 80)   // [n,80] frame-major
        val spkT = f(spk, 1, 256)
        var start = 0
        while (start < n) {
            val mid = min(start + chunk, n); val end = min(mid + block, n); val cur = mid - start; val L = end - start
            var xx = noise.copyOfRange(start * 80, end * 80)
            val cin = cond.copyOfRange(start * 256, end * 256)
            var nk = kc; var nv = vc
            f(cin, 1, L.toLong(), 256).use { cT ->
                for (s in 0 until steps) {
                    f(xx, 1, L.toLong(), 80).use { xT ->
                        f(floatArrayOf(ts[s]), 1).use { tT ->
                            f(floatArrayOf(ts[s + 1]), 1).use { rT ->
                                f(kc, depth.toLong(), 1, heads.toLong(), p, headDim.toLong()).use { kT ->
                                    f(vc, depth.toLong(), 1, heads.toLong(), p, headDim.toLong()).use { vT ->
                                        dit.run(mapOf("x" to xT, "t" to tT, "r" to rT, "cond" to cT, "spks" to spkT,
                                            "k_cache" to kT, "v_cache" to vT)).use { r ->
                                            val u = r.floats(0)
                                            val dt = ts[s] - ts[s + 1]
                                            xx = FloatArray(xx.size) { q -> xx[q] - dt * u[q] }
                                            nk = r.floats(1); nv = r.floats(2)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            kc = nk; vc = nv; p = (kc.size / (depth * heads * headDim)).toLong()
            System.arraycopy(xx, 0, mel, start * 80, cur * 80)
            start = mid
            if ((start / chunk) % 16 == 0) progress(0.1f + 0.85f * start / n)
        }
        spkT.close()
        timing.dit = System.nanoTime() - t0

        // ---- vocoder: mel [1,80,n], (mel+1)/2
        t0 = System.nanoTime()
        val m = FloatArray(80 * n)
        for (j in 0 until n) for (k in 0 until 80) m[k * n + j] = (mel[j * 80 + k] + 1f) / 2f
        val wav = f(m, 1, 80, n.toLong()).use { inp -> voc.run(mapOf("mel" to inp)).use { it.floats(0) } }
        timing.voc = System.nanoTime() - t0
        progress(1f)
        return wav
    }

    /**
     * Live conversion: feed() audio as it is spoken, onAudio gets the converted audio as soon as the models can
     * produce it. A port of export/stream_ref.py's Stream. Differences from convert(), checked on the box set to be
     * smaller than what a different noise draw changes (log-mel L1 0.27 / 0.33 vs 0.77):
     *  - BN upsampling is causal (pos = j/4, needs the next BN) instead of align_corners over the whole take;
     *  - Vocos runs on [v-left, v+hop+right) and keeps frames [v, v+hop): right frames (10 ms each) of look-ahead.
     * Not thread-safe: feed and finish from one thread, and no convert() meanwhile.
     */
    inner class Stream(seed: Long = 0, private val noiseIn: FloatArray? = null, private val left: Int = 32,
                       private val right: Int = 6, private val hop: Int = 4,
                       private val onAudio: (FloatArray) -> Unit) : AutoCloseable {
        private var pcm = FloatArray(16000 * 4)
        private var nPcm = 0
        private var fb = FloatArray(80 * 400)
        private var nFb = 0
        private var att = FloatArray(6 * 4 * reqCache * 128)
        private var cnn = FloatArray(6 * 1 * 256 * 8)
        private var off = offInit.toLong()
        private var i = 0
        private val bn = ArrayList<FloatArray>()
        private var start = 0
        private var kc = FloatArray(0); private var vc = FloatArray(0); private var p = 0L
        private val mel = ArrayList<FloatArray>()
        private var v = 0
        private val rnd = java.util.Random(seed)
        private val noise = ArrayList<FloatArray>()
        private val ts = FloatArray(steps + 1) { 1f - it.toFloat() / steps }
        private val spkT = f(spk, 1, 256)
        var samplesOut = 0L
            private set
        val timing = Timing()

        private fun noiseAt(j: Int): FloatArray {
            while (noise.size <= j) {
                val k = noise.size
                noise.add(if (noiseIn != null && (k + 1) * 80 <= noiseIn.size) noiseIn.copyOfRange(k * 80, (k + 1) * 80)
                          else FloatArray(80) { rnd.nextGaussian().toFloat() })
            }
            return noise[j]
        }

        private fun cond(j: Int): FloatArray {
            val nb = bn.size
            var i0 = j / 4; var w = (j % 4) / 4f
            if (i0 >= nb) { i0 = nb - 1; w = 0f }
            val i1 = min(i0 + 1, nb - 1)
            val a = bn[i0]; val b = bn[i1]
            return FloatArray(256) { a[it] * (1 - w) + b[it] * w }
        }

        /** 16 kHz samples as spoken (any block size); final = the take ended: flush everything. */
        fun feed(x: ShortArray, final: Boolean = false) {
            if (nPcm + x.size > pcm.size) pcm = pcm.copyOf(maxOf(pcm.size * 2, nPcm + x.size))
            for (k in x.indices) pcm[nPcm + k] = x[k] * (32767f / 32768f)
            nPcm += x.size
            // ---- new fbank frames
            var t0 = System.nanoTime()
            val T = if (nPcm < 400) 0 else 1 + (nPcm - 400) / 160
            if (T > nFb) {
                val seg = pcm.copyOfRange(160 * nFb, 160 * (T - 1) + 400)
                val o = f(seg, seg.size.toLong()).use { inp -> fe.run(mapOf("pcm" to inp)).use { it.floats(0) } }
                if ((nFb + T - nFb) * 80 > fb.size) fb = fb.copyOf(maxOf(fb.size * 2, T * 80))
                System.arraycopy(o, 0, fb, nFb * 80, o.size)
                nFb = T
            }
            timing.fbank += System.nanoTime() - t0
            // ---- content encoder windows
            t0 = System.nanoTime()
            while (i + win <= nFb) {
                val xs = fb.copyOfRange(i * 80, (i + win) * 80)
                f(xs, 1, win.toLong(), 80).use { a -> i64(off).use { b -> i64(reqCache.toLong()).use { c ->
                    f(att, 6, 4, reqCache.toLong(), 128).use { d -> f(cnn, 6, 1, 256, 8).use { e ->
                        asr.run(mapOf("xs" to a, "offset" to b, "req_cache" to c, "att_cache" to d, "cnn_cache" to e)).use { r ->
                            val o = r.floats(0)
                            for (k in 0 until o.size / 256) bn.add(o.copyOfRange(k * 256, (k + 1) * 256))
                            att = r.floats(1); cnn = r.floats(2)
                        }
                    } }
                } } }
                off += offStep; i += stride
            }
            timing.asr += System.nanoTime() - t0
            val nb = bn.size
            if (nb == 0) { if (final) close(); return }
            // ---- DiT chunks whose look-ahead is already there
            t0 = System.nanoTime()
            val nFinal = nb * up
            val avail = if (final) nFinal else up * (nb - 1) + 1
            while (true) {
                val mid: Int; val end: Int
                if (final) {
                    if (start >= nFinal) break
                    mid = min(start + chunk, nFinal); end = min(mid + block, nFinal)
                } else {
                    mid = start + chunk; end = mid + block
                    if (end > avail) break
                }
                val L = end - start
                val cin = FloatArray(L * 256)
                var xx = FloatArray(L * 80)
                for (j in 0 until L) {
                    System.arraycopy(cond(start + j), 0, cin, j * 256, 256)
                    System.arraycopy(noiseAt(start + j), 0, xx, j * 80, 80)
                }
                var nk = kc; var nv = vc
                f(cin, 1, L.toLong(), 256).use { cT ->
                    for (s in 0 until steps) {
                        f(xx, 1, L.toLong(), 80).use { xT -> f(floatArrayOf(ts[s]), 1).use { tT -> f(floatArrayOf(ts[s + 1]), 1).use { rT ->
                            f(kc, depth.toLong(), 1, heads.toLong(), p, headDim.toLong()).use { kT ->
                                f(vc, depth.toLong(), 1, heads.toLong(), p, headDim.toLong()).use { vT ->
                                    dit.run(mapOf("x" to xT, "t" to tT, "r" to rT, "cond" to cT, "spks" to spkT,
                                        "k_cache" to kT, "v_cache" to vT)).use { r ->
                                        val u = r.floats(0); val dt = ts[s] - ts[s + 1]
                                        xx = FloatArray(xx.size) { q -> xx[q] - dt * u[q] }
                                        nk = r.floats(1); nv = r.floats(2)
                                    }
                                }
                            }
                        } } }
                    }
                }
                kc = nk; vc = nv; p = (kc.size / (depth * heads * headDim)).toLong()
                for (j in 0 until mid - start) mel.add(xx.copyOfRange(j * 80, (j + 1) * 80))
                start = mid
            }
            timing.dit += System.nanoTime() - t0
            // ---- vocoder, hop frames at a time with left/right context
            t0 = System.nanoTime()
            val M = mel.size
            while (true) {
                val e: Int
                if (final) { if (v >= M) break; e = M } else { e = v + hop; if (e + right > M) break }
                val w0 = maxOf(0, v - left); val w1 = min(M, e + right); val n = w1 - w0
                val m = FloatArray(80 * n)
                for (j in 0 until n) { val fr = mel[w0 + j]; for (k in 0 until 80) m[k * n + j] = (fr[k] + 1f) / 2f }
                val wav = f(m, 1, 80, n.toLong()).use { inp -> voc.run(mapOf("mel" to inp)).use { it.floats(0) } }
                val a = (v - w0) * 160
                val b = if (final) wav.size else (e - w0) * 160
                if (b > a) { onAudio(wav.copyOfRange(a, b)); samplesOut += b - a }
                v = e
            }
            timing.voc += System.nanoTime() - t0
            if (final) close()
        }

        override fun close() { runCatching { spkT.close() } }
    }

    override fun close() {
        for (s in listOf(fe, asr, dit, voc)) runCatching { s.close() }
    }

    companion object {
        val FILES = listOf("frontend.onnx", "asr.onnx", "dit.onnx", "vocoder.onnx", "spk.bin", "meta.json")

        fun missing(dir: File) = FILES.filter { !File(dir, it).isFile }

        fun load(dir: File, threads: Int, spin: Boolean = false): W2nEngine = W2nEngine(dir, threads, spin)
    }
}
