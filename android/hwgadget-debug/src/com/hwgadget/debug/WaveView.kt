package com.hwgadget.debug

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/** The waveform of one recording (min/max per pixel column), with a playback cursor. */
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

    fun setSamples(s: ShortArray) {
        pcm = s
        cols = FloatArray(0)
        cursor = -1f
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width
        val h = height.toFloat()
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
