package com.hwgadget.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * The waveform of one recording (min/max per pixel column), or its spectrogram (0 Hz at the bottom, the rate's
 * Nyquist at the top, kHz lines), with a playback cursor.
 */
class WaveView(ctx: Context) : View(ctx) {
    private var pcm = ShortArray(0)
    private var cols = FloatArray(0)
    private val wave = Paint().apply { color = Color.rgb(90, 170, 255); strokeWidth = 1f }
    private val axis = Paint().apply { color = Color.rgb(80, 80, 80); strokeWidth = 1f }
    private val clip = Paint().apply { color = Color.rgb(255, 80, 80); strokeWidth = 1f }
    private val cursorPaint = Paint().apply { color = Color.WHITE; strokeWidth = 2f }
    /** Playback position, 0..1, or negative for none. */
    var cursor = -1f
        set(v) {
            field = v
            invalidate()
        }

    private var spec: Bitmap? = null
    private var specRate = 16000
    private val grid = Paint().apply { color = Color.argb(150, 255, 255, 255); strokeWidth = 1f }
    private val gridText = Paint().apply { color = Color.WHITE; textSize = 22f; isAntiAlias = true }

    fun setSamples(s: ShortArray) {
        pcm = s
        spec = null
        cols = FloatArray(0)
        cursor = -1f
        invalidate()
    }

    /** Columns of dB per bin (Dsp.spectrogram), coloured -100..-20 dBFS. */
    fun setSpectrogram(cols: Array<FloatArray>, rate: Int) {
        pcm = ShortArray(0)
        specRate = rate
        cursor = -1f
        if (cols.isEmpty()) {
            spec = null
            invalidate()
            return
        }
        val bins = cols[0].size
        val px = IntArray(cols.size * bins)
        for (x in cols.indices) for (k in 0 until bins) {
            val t = ((cols[x][k] + 100f) / 80f).coerceIn(0f, 1f)
            px[(bins - 1 - k) * cols.size + x] = heat(t)
        }
        spec = Bitmap.createBitmap(px, cols.size, bins, Bitmap.Config.ARGB_8888)
        invalidate()
    }

    /** Black -> blue -> red -> yellow -> white. */
    private fun heat(t: Float): Int {
        val r = (t * 3f).coerceIn(0f, 1f)
        val g = (t * 3f - 1.2f).coerceIn(0f, 1f)
        val b = if (t < 0.33f) t * 3f else (1f - (t - 0.33f) * 3f).coerceIn(0f, 1f) + (t * 3f - 2.2f).coerceIn(0f, 1f)
        return Color.rgb((r * 255).toInt(), (g * 255).toInt(), (b.coerceIn(0f, 1f) * 255).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width
        val h = height.toFloat()
        val sp = spec
        if (sp != null) {
            c.drawBitmap(sp, null, Rect(0, 0, w, height), null)
            val nyq = specRate / 2
            var khz = 2
            while (khz * 1000 < nyq) {
                val y = h - h * khz * 1000 / nyq
                if (khz % 4 == 0) {
                    c.drawLine(0f, y, w.toFloat(), y, grid)
                    c.drawText("$khz kHz", 4f, y - 4f, gridText)
                }
                khz += 2
            }
            if (cursor >= 0) c.drawLine(cursor * w, 0f, cursor * w, h, cursorPaint)
            return
        }
        val mid = h / 2
        c.drawColor(Color.rgb(24, 24, 24))
        c.drawLine(0f, mid, w.toFloat(), mid, axis)
        if (pcm.isEmpty() || w == 0) return
        if (cols.size != w * 2) {
            cols = FloatArray(w * 2)
            val per = max(1, pcm.size / w)
            for (x in 0 until w) {
                var lo = 0
                var hi = 0
                val start = (x.toLong() * pcm.size / w).toInt()
                val end = minOf(pcm.size, start + per)
                for (i in start until end) {
                    val v = pcm[i].toInt()
                    if (v < lo) lo = v
                    if (v > hi) hi = v
                }
                cols[2 * x] = lo / 32768f
                cols[2 * x + 1] = hi / 32768f
            }
        }
        for (x in 0 until w) {
            val lo = cols[2 * x]
            val hi = cols[2 * x + 1]
            val p = if (abs(lo) > 0.99f || hi > 0.99f) clip else wave
            c.drawLine(x.toFloat(), mid - hi * mid, x.toFloat(), mid - lo * mid, p)
        }
        if (cursor >= 0) c.drawLine(cursor * w, 0f, cursor * w, h, cursorPaint)
    }
}
