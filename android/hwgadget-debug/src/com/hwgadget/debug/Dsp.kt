package com.hwgadget.debug

import kotlin.math.atan2
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The phone-side mic processing chain, applied to the box's audio after decoding. The raw recording is always kept;
 * the chain runs on it for playback and export, so each module can be switched and compared (A/B) on the same take.
 * Pure Kotlin (no Android), so it also runs on a PC against WAV files (tools/DspCli.kt).
 *
 * Order: high-pass -> noise suppression -> formant shift -> presence (high shelf) -> AGC -> limiter. Works on any rate (16/24 kHz),
 * in 10 ms hops; process() takes any block size and returns what's ready (the noise suppressor holds 30 ms, the
 * limiter 5 ms: Chain.delay).
 */
data class DspSettings(
    val hpf: Boolean = true,
    val hpfHz: Int = 100,
    /** Spectral noise suppression (a Wiener gain on a tracked noise floor). Careful: whispers are noise-like. */
    val ns: Boolean = false,
    /** The most it takes off a bin, dB. */
    val nsDb: Int = 12,
    /**
     * Formants moved down by shiftPct percent (a whisper's sit higher than voiced speech's, F1 most: the mismatch
     * the ASR models trained on voiced speech see). The spectrum's envelope is compressed toward 0 Hz.
     */
    val shift: Boolean = false,
    val shiftPct: Int = 10,
    /**
     * LPC re-voicing: a whisper's vocal-tract filter (LPC, every 10 ms) driven by a pulse train at voiceF0 instead of
     * its breath noise, so vowels come out voiced (robotic, one flat pitch: the tones stay lost). Hiss-like sounds
     * (s, sh, f) and pauses keep their own noise.
     */
    val voice: Boolean = false,
    val voiceF0: Int = 140,
    /** A high shelf from 3 kHz: brings forward the consonants (and a whisper's) that carry the words. */
    val presence: Boolean = false,
    val presenceDb: Int = 6,
    /** Speech level to target, with a noise gate so pauses aren't pumped up. */
    val agc: Boolean = true,
    val agcTargetDb: Int = -20,
    val agcMaxDb: Int = 24,
    /** A look-ahead peak limiter at -1 dBFS: AGC and presence can't clip. */
    val limiter: Boolean = true,
) {
    val anyOn get() = hpf || ns || voice || shift || presence || agc || limiter

    fun encode() = listOf(hpf.b, hpfHz, ns.b, nsDb, presence.b, presenceDb, agc.b, agcTargetDb, agcMaxDb, limiter.b,
        shift.b, shiftPct, voice.b, voiceF0).joinToString(",")

    fun describe(): String {
        val on = ArrayList<String>()
        if (hpf) on.add("HPF $hpfHz Hz")
        if (ns) on.add("NS -$nsDb dB")
        if (voice) on.add("voicing ${voiceF0} Hz")
        if (shift) on.add("formants -$shiftPct%")
        if (presence) on.add("presence +$presenceDb dB")
        if (agc) on.add("AGC $agcTargetDb dBFS (max +$agcMaxDb)")
        if (limiter) on.add("limiter")
        return if (on.isEmpty()) "off" else on.joinToString(", ")
    }

    companion object {
        private val Boolean.b get() = if (this) 1 else 0

        fun decode(s: String?): DspSettings {
            val v = s?.split(",")?.mapNotNull { it.trim().toIntOrNull() } ?: return DspSettings()
            if (v.size != 10 && v.size != 12 && v.size != 14) return DspSettings()
            val d = DspSettings()
            return DspSettings(hpf = v[0] != 0, hpfHz = v[1], ns = v[2] != 0, nsDb = v[3], presence = v[4] != 0,
                presenceDb = v[5], agc = v[6] != 0, agcTargetDb = v[7], agcMaxDb = v[8], limiter = v[9] != 0,
                shift = v.getOrNull(10)?.let { it != 0 } ?: d.shift, shiftPct = v.getOrNull(11) ?: d.shiftPct,
                voice = v.getOrNull(12)?.let { it != 0 } ?: d.voice, voiceF0 = v.getOrNull(13) ?: d.voiceF0)
        }
    }
}

class Dsp private constructor() {

    /** One chain instance per stream (it holds state). */
    class Chain(val rate: Int, val s: DspSettings) {
        private val hop = rate / 100
        private val hpf = if (s.hpf) Biquad.highPass(rate, s.hpfHz.toDouble()) else null
        private val ns = if (s.ns) NoiseSuppressor(rate, hop, s.nsDb) else null
        private val voicer = if (s.voice) Voicer(rate, hop, s.voiceF0.toDouble()) else null
        private val fshift = if (s.shift) FormantShift(hop, 1.0 - s.shiftPct / 100.0) else null
        private val shelf = if (s.presence) Biquad.highShelf(rate, 3000.0, s.presenceDb.toDouble()) else null
        private val agc = if (s.agc) Agc(rate, hop, s.agcTargetDb.toDouble(), s.agcMaxDb.toDouble()) else null
        private val lim = if (s.limiter) Limiter(rate) else null

        /** Samples between a sample going in and coming out. */
        val delay = (ns?.delay ?: 0) + (fshift?.delay ?: 0) + (lim?.delay ?: 0)

        private val inBuf = FloatArray(hop)
        private var inN = 0
        private val blk = FloatArray(hop)

        /** Any number of samples in; whole hops out (a multiple of 10 ms, delayed by [delay]). */
        fun process(pcm: ShortArray, n: Int = pcm.size): ShortArray {
            val out = ShortArray(((inN + n) / hop) * hop)
            var o = 0
            for (i in 0 until n) {
                inBuf[inN++] = pcm[i].toFloat()
                if (inN == hop) {
                    runHop(inBuf, blk)
                    for (k in 0 until hop) out[o++] = clip16(blk[k])
                    inN = 0
                }
            }
            return out
        }

        private fun runHop(x: FloatArray, y: FloatArray) {
            System.arraycopy(x, 0, y, 0, hop)
            hpf?.run(y)
            ns?.run(y)
            voicer?.run(y)
            fshift?.run(y)
            shelf?.run(y)
            agc?.run(y)
            lim?.run(y)
        }

        /** A whole recording, time-aligned with the input (same length). */
        fun processAll(pcm: ShortArray): ShortArray {
            val padded = pcm.copyOf(pcm.size + delay + hop)
            val y = process(padded)
            val out = ShortArray(pcm.size)
            System.arraycopy(y, delay, out, 0, min(pcm.size, y.size - delay))
            return out
        }

        /** The last hop's AGC gain, dB (0 without AGC). */
        val agcGainDb get() = agc?.gainDb ?: 0.0
    }

    // ---- stages ----

    /** RBJ cookbook biquad, transposed direct form II. */
    class Biquad(private val b0: Double, private val b1: Double, private val b2: Double,
                 private val a1: Double, private val a2: Double) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun run(x: FloatArray) {
            for (i in x.indices) {
                val v = x[i].toDouble()
                val y = b0 * v + z1
                z1 = b1 * v - a1 * y + z2
                z2 = b2 * v - a2 * y
                x[i] = y.toFloat()
            }
        }

        companion object {
            fun highPass(rate: Int, hz: Double, q: Double = sqrt(0.5)): Biquad {
                val w = 2 * PI * hz / rate
                val al = sin(w) / (2 * q)
                val c = cos(w)
                val a0 = 1 + al
                return Biquad((1 + c) / 2 / a0, -(1 + c) / a0, (1 + c) / 2 / a0, -2 * c / a0, (1 - al) / a0)
            }

            /** Shelf slope 1: half the gain at hz. */
            fun highShelf(rate: Int, hz: Double, db: Double): Biquad {
                val a = 10.0.pow(db / 40)
                val w = 2 * PI * hz / rate
                val c = cos(w)
                val al = sin(w) / 2 * sqrt(2.0)
                val sa = 2 * sqrt(a) * al
                val a0 = (a + 1) - (a - 1) * c + sa
                return Biquad(
                    a * ((a + 1) + (a - 1) * c + sa) / a0,
                    -2 * a * ((a - 1) + (a + 1) * c) / a0,
                    a * ((a + 1) + (a - 1) * c - sa) / a0,
                    2 * ((a - 1) - (a + 1) * c) / a0,
                    ((a + 1) - (a - 1) * c - sa) / a0)
            }
        }
    }

    /**
     * STFT Wiener filter: 40 ms sqrt-Hann frames every 10 ms, a per-bin noise floor that follows the minimum (down
     * fast, up 3 dB/s), and decision-directed a-priori SNR (smooths the gains: less "musical" noise).
     */
    class NoiseSuppressor(rate: Int, private val hop: Int, maxDb: Int) {
        private val win = hop * 4
        private val nfft = Integer.highestOneBit(win - 1) shl 1
        private val bins = nfft / 2 + 1
        private val w = DoubleArray(win) { sqrt(0.5 - 0.5 * cos(2 * PI * it / win)) }   // periodic sqrt-Hann
        private val frame = DoubleArray(win)
        private val ola = DoubleArray(win)
        private val re = DoubleArray(nfft)
        private val im = DoubleArray(nfft)
        private val psd = DoubleArray(bins)
        private val noise = DoubleArray(bins)
        private val gPrev = DoubleArray(bins) { 1.0 }
        private val postPrev = DoubleArray(bins) { 1.0 }
        private val floorGain = 10.0.pow(-maxDb / 20.0)
        private val rise = 10.0.pow(3.0 * hop / rate / 10)   // +3 dB per second
        private var frames = 0
        val delay = win - hop

        private companion object { const val BIAS = 2.0 }

        fun run(x: FloatArray) {
            System.arraycopy(frame, hop, frame, 0, win - hop)
            for (i in 0 until hop) frame[win - hop + i] = x[i].toDouble()
            java.util.Arrays.fill(re, 0.0)
            java.util.Arrays.fill(im, 0.0)
            for (i in 0 until win) re[i] = frame[i] * w[i]
            fft(re, im, false)
            for (k in 0 until bins) {
                val p = re[k] * re[k] + im[k] * im[k]
                psd[k] = if (frames == 0) p else 0.9 * psd[k] + 0.1 * p
                // The first 100 ms (the window filling, then the room before the first word): the floor is their mean.
                if (frames < 10) noise[k] = if (frames < 3) p else noise[k] + (p - noise[k]) / (frames - 2)
                else if (psd[k] < noise[k]) noise[k] = 0.8 * noise[k] + 0.2 * psd[k]
                else noise[k] *= rise
                val n = max(noise[k] * BIAS, 1e-3)   // a minimum sits under the mean
                val post = p / n
                val prio = 0.98 * gPrev[k] * gPrev[k] * postPrev[k] + 0.02 * max(post - 1, 0.0)
                val g = max(prio / (1 + prio), floorGain)
                gPrev[k] = g
                postPrev[k] = post
                re[k] *= g
                im[k] *= g
                if (k in 1 until nfft / 2) {   // the mirrored half
                    re[nfft - k] = re[k]
                    im[nfft - k] = -im[k]
                }
            }
            frames++
            fft(re, im, true)
            // sqrt-Hann in and out at 75 % overlap: the windows sum to 2.
            for (i in 0 until win) ola[i] += re[i] * w[i] * 0.5
            for (i in 0 until hop) x[i] = ola[i].toFloat()
            System.arraycopy(ola, hop, ola, 0, win - hop)
            java.util.Arrays.fill(ola, win - hop, win, 0.0)
        }
    }

    /**
     * Formant shift by spectral warping: the same 40 ms sqrt-Hann frames as the noise suppressor; each output bin k
     * takes the magnitude found at k / ratio in the input (ratio < 1: everything moves down), with the input's phase
     * there. A whisper has no pitch to keep (it's noise shaped by the vocal tract), so moving the magnitude is the
     * whole change; voiced parts come out rougher. The top (1 - ratio) of the band has nothing to take and goes quiet.
     */
    class FormantShift(private val hop: Int, private val ratio: Double) {
        private val win = hop * 4
        private val nfft = Integer.highestOneBit(win - 1) shl 1
        private val bins = nfft / 2 + 1
        private val w = DoubleArray(win) { sqrt(0.5 - 0.5 * cos(2 * PI * it / win)) }
        private val frame = DoubleArray(win)
        private val ola = DoubleArray(win)
        private val re = DoubleArray(nfft)
        private val im = DoubleArray(nfft)
        private val mag = DoubleArray(bins)
        private val ph = DoubleArray(bins)      // the input's phase, last frame
        private val freq = DoubleArray(bins)    // each input bin's measured frequency
        private val outPh = DoubleArray(bins)   // the output's running phase
        val delay = win - hop

        fun run(x: FloatArray) {
            System.arraycopy(frame, hop, frame, 0, win - hop)
            for (i in 0 until hop) frame[win - hop + i] = x[i].toDouble()
            java.util.Arrays.fill(re, 0.0)
            java.util.Arrays.fill(im, 0.0)
            // The frame goes in centered on index 0 (zero phase), so bins that start and run in step add up at the
            // frame's middle, where the window is high, not at its edges.
            for (i in 0 until win) re[(i - win / 2 + nfft) % nfft] = frame[i] * w[i]
            fft(re, im, false)
            for (k in 0 until bins) {
                mag[k] = sqrt(re[k] * re[k] + im[k] * im[k])
                val p = atan2(im[k], re[k])
                // The bin's true frequency (rad/sample) from its phase advance over the hop (phase vocoder).
                val expect = 2 * PI * k * hop / nfft
                var d = p - ph[k] - expect
                d -= 2 * PI * Math.rint(d / (2 * PI))
                freq[k] = (expect + d) / hop
                ph[k] = p
            }
            for (k in 0 until bins) {
                val src = k / ratio
                val i0 = src.toInt()
                val m = if (i0 + 1 < bins) {
                    val f = src - i0
                    mag[i0] * (1 - f) + mag[i0 + 1] * f
                } else 0.0
                // The output's phase runs at the moved frequency, so a steady part stays coherent frame to frame.
                val j = min((src + 0.5).toInt(), bins - 1)
                outPh[k] += hop * freq[j] * ratio
                outPh[k] -= 2 * PI * Math.rint(outPh[k] / (2 * PI))
                re[k] = m * cos(outPh[k])
                im[k] = m * sin(outPh[k])
                if (k in 1 until nfft / 2) {
                    re[nfft - k] = re[k]
                    im[nfft - k] = -im[k]
                }
            }
            im[0] = 0.0
            im[nfft / 2] = 0.0
            fft(re, im, true)
            for (i in 0 until win) ola[i] += re[(i - win / 2 + nfft) % nfft] * w[i] * 0.5
            for (i in 0 until hop) x[i] = ola[i].toFloat()
            System.arraycopy(ola, hop, ola, 0, win - hop)
            java.util.Arrays.fill(ola, win - hop, win, 0.0)
        }
    }

    /**
     * LPC re-voicing of a whisper. Each 10 ms hop: LPC (order rate/1000 + 4) from the last 20 ms (Hann), the hop's
     * residual through A(z) (the breath noise, its level kept), then the all-pole 1/A(z) driven by a mix of a pulse
     * train (unit RMS) and that residual. How much pulse depends on how vowel-like the hop is (low-frequency
     * weighted: r1/r0) and how far over the tracked noise floor it is, so s/sh/f and pauses stay noise.
     * The filter's state runs on across hops; no delay.
     */
    class Voicer(private val rate: Int, private val hop: Int, private val f0: Double) {
        private val order = rate / 1000 + 4
        private val win = 2 * hop
        private val w = DoubleArray(win) { 0.5 - 0.5 * cos(2 * PI * (it + 0.5) / win) }
        private val hist = DoubleArray(win)             // the last 20 ms of input
        private val a = DoubleArray(order + 1)           // A(z) = 1 + a1 z^-1 + ...
        private val xMem = DoubleArray(order)            // past inputs, for the residual
        private val yMem = DoubleArray(order)            // past outputs, for 1/A(z)
        private val r = DoubleArray(order + 1)
        private val tmp = DoubleArray(order + 1)
        private val res = DoubleArray(hop)
        private var phase = 0.0                          // samples into the current pitch period
        private var period = rate / f0
        private var floorDb = Double.NaN
        private var vib = 0.0
        private val rnd = java.util.Random(1)

        /** How voiced the last hop came out, 0..1 (for tests). */
        var lastMix = 0.0
            private set

        fun run(x: FloatArray) {
            System.arraycopy(hist, hop, hist, 0, win - hop)
            for (i in 0 until hop) hist[win - hop + i] = x[i].toDouble()
            // Autocorrelation of the windowed 20 ms, a little lag window and white-noise floor for stability.
            for (k in 0..order) {
                var acc = 0.0
                for (i in k until win) acc += hist[i] * w[i] * hist[i - k] * w[i - k]
                r[k] = acc * exp(-0.5 * (2 * PI * 60.0 * k / rate).let { it * it })
            }
            r[0] *= 1.0001
            val energy = r[0]
            if (energy < 1e-3) {   // digital silence: pass through, keep the state quiet
                lastMix = 0.0
                for (i in 0 until hop) push(x[i].toDouble(), x[i].toDouble())
                return
            }
            levinson()
            // The residual (breath noise), sample by sample with the running input history.
            var re = 0.0
            for (i in 0 until hop) {
                val xi = x[i].toDouble()
                var e = xi
                for (k in 1..order) e += a[k] * xMem[k - 1]
                res[i] = e
                re += e * e
                shiftIn(xMem, xi)
            }
            val gain = sqrt(re / hop)
            // How vowel-like (energy low in the band) and how far over the floor.
            val r1 = r[1] / r[0]
            val db = 10 * log10(energy / win + 1e-9)
            floorDb = if (floorDb.isNaN()) db else if (db < floorDb) floorDb + 0.5 * (db - floorDb)
                else floorDb + 0.002 * (db - floorDb)
            val vowel = ((r1 - 0.3) / 0.4).coerceIn(0.0, 1.0)
            val speech = ((db - floorDb - 6) / 6).coerceIn(0.0, 1.0)
            val mix = vowel * speech
            lastMix = mix
            val pm = sqrt(mix)
            val nm = sqrt(1 - 0.95 * mix)   // a little breath stays even on vowels
            for (i in 0 until hop) {
                // Pulse train with a slow wobble (+-2%) so it doesn't sound like a pure buzz.
                var pulse = 0.0
                phase += 1.0
                if (phase >= period) {
                    phase -= period
                    vib += 0.07
                    period = rate / (f0 * (1 + 0.02 * sin(vib) + 0.005 * rnd.nextGaussian()))
                    pulse = sqrt(period)   // unit RMS over a period
                }
                val ex = pm * pulse * gain + nm * res[i]
                var y = ex
                for (k in 1..order) y -= a[k] * yMem[k - 1]
                shiftIn(yMem, y)
                x[i] = y.toFloat()
            }
        }

        private fun push(xi: Double, yi: Double) {
            shiftIn(xMem, xi)
            shiftIn(yMem, yi)
        }

        private fun shiftIn(m: DoubleArray, v: Double) {
            System.arraycopy(m, 0, m, 1, m.size - 1)
            m[0] = v
        }

        /** Levinson-Durbin on r[] into a[] (a[0] = 1). */
        private fun levinson() {
            java.util.Arrays.fill(a, 0.0)
            a[0] = 1.0
            var err = r[0]
            for (i in 1..order) {
                var acc = r[i]
                for (j in 1 until i) acc += a[j] * r[i - j]
                val k = -acc / err
                for (j in 0..i) tmp[j] = a[j]
                for (j in 1 until i) a[j] = tmp[j] + k * tmp[i - j]
                a[i] = k
                err *= (1 - k * k)
                if (err <= 0) break
            }
        }
    }

    /**
     * Speech-level AGC: each 10 ms hop's level counts as speech when it's 9 dB over the tracked noise floor; the speech
     * level (300 ms average) sets the gain toward the target. Gain falls fast (20 ms) and rises slowly (400 ms);
     * pauses hold it, so the noise between words isn't pumped up.
     */
    class Agc(rate: Int, private val hop: Int, private val target: Double, private val maxGain: Double) {
        private val hopS = hop.toDouble() / rate
        private var floorDb = Double.NaN
        private var speechDb = Double.NaN
        var gainDb = 0.0
            private set
        private var gainLin = 1.0

        fun run(x: FloatArray) {
            var e = 0.0
            for (v in x) e += v.toDouble() * v
            val lvl = 10 * log10(e / hop / (32768.0 * 32768.0) + 1e-12)
            floorDb = when {
                floorDb.isNaN() -> lvl
                lvl < floorDb -> floorDb + (lvl - floorDb) * coef(0.05)
                else -> floorDb + (lvl - floorDb) * coef(5.0)
            }
            if (lvl > floorDb + 9 && lvl > -65) {
                speechDb = if (speechDb.isNaN()) lvl else speechDb + (lvl - speechDb) * coef(0.3)
                val want = (target - speechDb).coerceIn(-12.0, maxGain)
                gainDb += (want - gainDb) * coef(if (want < gainDb) 0.02 else 0.4)
            }
            val g1 = 10.0.pow(gainDb / 20)
            for (i in x.indices) {   // ramp across the hop: no steps
                val g = gainLin + (g1 - gainLin) * (i + 1) / hop
                x[i] = (x[i] * g).toFloat()
            }
            gainLin = g1
        }

        private fun coef(tau: Double) = 1 - exp(-hopS / tau)
    }

    /** Peak limiter, ceiling -1 dBFS, 5 ms look-ahead, 80 ms release. */
    class Limiter(rate: Int) {
        val delay = rate / 200
        private val ceil = 32768.0 * 10.0.pow(-1.0 / 20)
        private val line = FloatArray(delay + 1)
        private var pos = 0
        private val need = DoubleArray(delay + 1) { 1.0 }   // each sample's own needed gain, same ring
        private var env = 1.0
        private val att = 1 - exp(-1.0 / (delay / 3.0))
        private val rel = 1 - exp(-1.0 / (rate * 0.08))

        fun run(x: FloatArray) {
            for (i in x.indices) {
                val v = x[i]
                line[pos] = v
                need[pos] = min(1.0, ceil / max(abs(v.toDouble()), 1.0))
                pos = (pos + 1) % line.size
                var gmin = 1.0
                for (g in need) if (g < gmin) gmin = g
                env += (gmin - env) * (if (gmin < env) att else rel)
                // pos is now the oldest sample: out it goes, at the gain the window ahead of it needs.
                x[i] = (line[pos] * env).toFloat().coerceIn(-ceil.toFloat(), ceil.toFloat())
            }
        }
    }

    companion object {
        fun clip16(v: Float): Short = (if (v > 32767f) 32767f else if (v < -32768f) -32768f else v).toInt().toShort()

        /** In-place radix-2 FFT; the inverse scales by 1/n. */
        fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    var t = re[i]; re[i] = re[j]; re[j] = t
                    t = im[i]; im[i] = im[j]; im[j] = t
                }
            }
            var len = 2
            while (len <= n) {
                val ang = 2 * PI / len * (if (inverse) 1 else -1)
                val wr = cos(ang)
                val wi = sin(ang)
                var i = 0
                while (i < n) {
                    var cr = 1.0
                    var ci = 0.0
                    for (k in 0 until len / 2) {
                        val ur = re[i + k]
                        val ui = im[i + k]
                        val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                        val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                        re[i + k] = ur + vr
                        im[i + k] = ui + vi
                        re[i + k + len / 2] = ur - vr
                        im[i + k + len / 2] = ui - vi
                        val nr = cr * wr - ci * wi
                        ci = cr * wi + ci * wr
                        cr = nr
                    }
                    i += len
                }
                len = len shl 1
            }
            if (inverse) for (i in 0 until n) {
                re[i] /= n
                im[i] /= n
            }
        }

        /**
         * Spectrogram for display: dB per bin (0..rate/2) per 10 ms column, 32 ms Hann frames (512 / 1024-point FFT).
         * Returns columns of bins/2+1 values.
         */
        fun spectrogram(pcm: ShortArray, rate: Int, maxCols: Int = 2000): Array<FloatArray> {
            val nfft = if (rate > 16000) 1024 else 512
            val win = DoubleArray(nfft) { 0.5 - 0.5 * cos(2 * PI * it / nfft) }
            val step = max(rate / 100, (pcm.size - nfft).coerceAtLeast(0) / maxCols + 1)
            val cols = if (pcm.size < nfft) 0 else (pcm.size - nfft) / step + 1
            val re = DoubleArray(nfft)
            val im = DoubleArray(nfft)
            val norm = (nfft / 4.0) * 32768.0   // a full-scale sine's bin with this window
            return Array(cols) { c ->
                val off = c * step
                for (i in 0 until nfft) {
                    re[i] = pcm[off + i] * win[i]
                    im[i] = 0.0
                }
                fft(re, im, false)
                FloatArray(nfft / 2 + 1) { k ->
                    val m = sqrt(re[k] * re[k] + im[k] * im[k]) / norm
                    (20 * ln(m + 1e-9) / ln(10.0)).toFloat()
                }
            }
        }

        /**
         * Is it a whisper? The share of speech frames (40 ms, over the noise floor by 10 dB) with a pitch: normalized
         * autocorrelation over 0.5 at a lag of 70-400 Hz. Voiced speech gives ~0.5 and up, a whisper under ~0.15.
         * Returns the share and how many speech frames it saw (few = no verdict).
         */
        fun voicedShare(pcm: ShortArray, inRate: Int): Pair<Double, Int> {
            // Low-passed (two poles at 1 kHz: the pitch harmonics dominate) and taken down to ~8 kHz, frames every
            // 20 ms: a 10 s take costs a few ms.
            val dec = (inRate / 8000).coerceAtLeast(1)
            val rate = inRate / dec
            val c = 1 - exp(-2 * PI * 1000.0 / inRate)
            var z1 = 0.0
            var z2 = 0.0
            val x = DoubleArray(pcm.size / dec)
            for (i in pcm.indices) {
                z1 += c * (pcm[i] - z1)
                z2 += c * (z1 - z2)
                if (i % dec == 0 && i / dec < x.size) x[i / dec] = z2
            }
            val n = rate / 25
            val hop = rate / 50
            val minLag = rate / 400
            val maxLag = rate / 70
            val dbs = ArrayList<Double>()
            val starts = ArrayList<Int>()
            var st = 0
            while (st + n + maxLag <= x.size) {
                var e = 0.0
                for (i in st until st + n) e += x[i] * x[i]
                dbs.add(10 * log10(e / n + 1e-9))
                starts.add(st)
                st += hop
            }
            if (dbs.isEmpty()) return 0.0 to 0
            val floor = dbs.sorted()[dbs.size / 10]
            var speech = 0
            var voiced = 0
            for (f in dbs.indices) {
                if (dbs[f] < floor + 10) continue
                speech++
                val s0 = starts[f]
                var best = 0.0
                for (lag in minLag..maxLag) {
                    var xy = 0.0; var xx = 0.0; var yy = 0.0
                    for (i in s0 until s0 + n) {
                        xy += x[i] * x[i + lag]; xx += x[i] * x[i]; yy += x[i + lag] * x[i + lag]
                    }
                    val v = xy / sqrt(xx * yy + 1e-9)
                    if (v > best) best = v
                }
                if (best > 0.5) voiced++
            }
            return (if (speech == 0) 0.0 else voiced.toDouble() / speech) to speech
        }

        /** Energy share above hz (0..1) and the level of each band, for a quick "are the highs there" readout. */
        fun bandReport(pcm: ShortArray, rate: Int): String {
            val spec = spectrogram(pcm, rate, 400)
            if (spec.isEmpty()) return "too short"
            val bins = spec[0].size
            val hzPerBin = rate / 2.0 / (bins - 1)
            val edges = listOf(0, 1000, 4000, 8000, 12000).filter { it < rate / 2 } + (rate / 2)
            val e = DoubleArray(edges.size - 1)
            for (col in spec) {
                for (k in col.indices) {
                    val hz = k * hzPerBin
                    val b = edges.indexOfLast { it <= hz }.coerceAtMost(e.size - 1)
                    e[b] += 10.0.pow(col[k] / 10.0)
                }
            }
            val total = e.sum().coerceAtLeast(1e-30)
            return e.indices.joinToString("  ") { b ->
                "%d-%dk %.0f dB".format(edges[b] / 1000, edges[b + 1] / 1000, 10 * log10(e[b] / total + 1e-12))
            }
        }
    }
}
