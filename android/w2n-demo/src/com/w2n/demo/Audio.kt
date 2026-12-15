package com.w2n.demo

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Small sample-level helpers: level matching, the box's button-click trim, resampling. */
object Audio {
    /** RMS of the speech in x, dBFS: 20 ms frames, the loudest ones (top 40 %, those above -65 dBFS). */
    fun speechDb(x: FloatArray, rate: Int = 16000): Double {
        val n = rate / 50
        val e = ArrayList<Double>()
        var i = 0
        while (i + n <= x.size) {
            var s = 0.0
            for (k in i until i + n) s += x[k].toDouble() * x[k]
            e.add(s / n)
            i += n
        }
        if (e.isEmpty()) return -90.0
        e.sortDescending()
        val top = e.take(max(1, e.size * 4 / 10)).filter { it > 10.0.pow(-6.5) }
        if (top.isEmpty()) return -90.0
        return 10 * log10(top.average() + 1e-12)
    }

    /** x scaled so its speech sits at targetDb, the gain capped at +30 dB and the peak at 0.95. */
    fun matchLevel(x: FloatArray, targetDb: Double): FloatArray {
        val now = speechDb(x)
        if (now <= -89) return x
        var g = 10.0.pow((targetDb - now).coerceAtMost(30.0) / 20).toFloat()
        var peak = 0f
        for (v in x) peak = max(peak, abs(v))
        if (peak * g > 0.95f) g = 0.95f / peak
        return FloatArray(x.size) { x[it] * g }
    }

    fun toFloat(pcm: ShortArray) = FloatArray(pcm.size) { pcm[it] / 32768f }

    fun toShort(x: FloatArray) = ShortArray(x.size) { (x[it] * 32767f).toInt().coerceIn(-32768, 32767).toShort() }

    /** pcm without its last ms (the box button's click, ~260 ms), faded over the last 10 ms left. */
    fun trimTail(pcm: ShortArray, rate: Int, ms: Int): ShortArray {
        val keep = pcm.size - rate * ms / 1000
        if (ms <= 0 || keep <= rate / 10) return pcm
        val out = pcm.copyOf(keep)
        val fade = minOf(rate / 100, keep)
        for (i in 0 until fade) {
            val k = keep - fade + i
            out[k] = (out[k] * (fade - i).toFloat() / fade).toInt().toShort()
        }
        return out
    }

    /** Linear resampling (24 kHz box audio -> the model's 16 kHz). */
    fun resample(x: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to) return x
        val n = (x.size.toLong() * to / from).toInt()
        return ShortArray(n) { i ->
            val p = i.toDouble() * from / to
            val k = p.toInt().coerceAtMost(x.size - 1)
            val f = p - k
            val b = x[(k + 1).coerceAtMost(x.size - 1)]
            (x[k] * (1 - f) + b * f).toInt().toShort()
        }
    }

    fun rmsDb(x: ShortArray): Double {
        if (x.isEmpty()) return -90.0
        var s = 0.0
        for (v in x) s += v.toDouble() * v
        val r = sqrt(s / x.size)
        return if (r < 1) -90.0 else 20 * log10(r / 32768.0)
    }
}
