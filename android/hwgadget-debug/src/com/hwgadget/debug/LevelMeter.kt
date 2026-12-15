package com.hwgadget.debug

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A segmented LED-style level meter, -60..0 dBFS. The thin one-colour progress bar it replaces barely moved:
 * -80 dB at the left squashed speech into the middle third, and a whisper looked the same as silence.
 * Green up to -18 dB, amber to -6, red above. Unlit segments stay faintly drawn so the scale is visible.
 * The bar jumps up at once and falls back at [FALL_DB_S] (readings come only every 80-250 ms); a peak mark holds
 * for a second, so a short word still leaves a trace.
 */
@Composable
fun LevelMeter(db: Double, modifier: Modifier = Modifier, active: Boolean = true, height: Dp = 18.dp,
               showValue: Boolean = true) {
    val target by rememberUpdatedState(db.toFloat())
    var shown by remember { mutableFloatStateOf(FLOOR) }
    var peak by remember { mutableFloatStateOf(FLOOR) }
    LaunchedEffect(Unit) {
        var last = 0L
        var peakAt = 0L
        while (true) withFrameNanos { now ->
            val dt = if (last == 0L) 0f else (now - last) / 1e9f
            last = now
            val t = target.coerceIn(FLOOR, 0f)
            shown = if (t >= shown) t else maxOf(t, shown - FALL_DB_S * dt)
            if (t >= peak) {
                peak = t
                peakAt = now
            } else if (now - peakAt > 1_000_000_000L) peak = maxOf(t, peak - PEAK_FALL_DB_S * dt)
        }
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(Modifier.weight(1f).height(height)) {
            val gap = 2.dp.toPx()
            val w = (size.width - gap * (SEGMENTS - 1)) / SEGMENTS
            val lit = ((shown - FLOOR) / -FLOOR * SEGMENTS).toInt()
            val peakSeg = (((peak - FLOOR) / -FLOOR * SEGMENTS).toInt() - 1).coerceIn(0, SEGMENTS - 1)
            val r = CornerRadius(2.dp.toPx())
            for (i in 0 until SEGMENTS) {
                val segDb = FLOOR + (i + 1) * -FLOOR / SEGMENTS
                val c = when {
                    !active -> GREY
                    segDb > -6f -> RED
                    segDb > -18f -> AMBER
                    else -> GREEN
                }
                val on = i < lit || (i == peakSeg && peak > FLOOR + 1f)
                drawRoundRect(if (on) c else c.copy(alpha = 0.14f), Offset(i * (w + gap), 0f), Size(w, size.height), r)
            }
        }
        if (showValue) Text(if (db <= FLOOR) "  —" else "%3.0f dB".format(db),
            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.width(52.dp))
    }
}

private const val FLOOR = -60f
private const val SEGMENTS = 30
private const val FALL_DB_S = 30f
private const val PEAK_FALL_DB_S = 20f
private val GREEN = Color(0xFF2E9E5B)
private val AMBER = Color(0xFFF2B33D)
private val RED = Color(0xFFE5484D)
private val GREY = Color(0xFF8A8A8A)
