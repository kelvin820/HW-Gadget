package com.hwgadget.debug

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import android.media.AudioFormat as AF

/**
 * Loopback delay measurement: the phone plays chirps on the chosen output while the box's mic is live; the box
 * hears them and sends them back over BLE. Loop = when a chirp comes back - when the app handed it to the output:
 * the same path as monitoring (box mic -> BLE -> phone -> output), just walked from the other end.
 *
 * Split: Android says how long the output itself holds a chirp ("Android output"); the rest is box + BLE plus
 * whatever the output device holds that Android doesn't know about. Run it once on the phone speaker (Android
 * knows its delay well, so the rest there is box + BLE) and once on the earbuds: the difference in the rest is the
 * earbuds' hidden delay.
 */
class Latency(ctx: Context, private val report: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val player = Player(ctx)
    private val rate = 16000
    private val block = 160   // 10 ms
    private val template = chirp(rate)
    /** The box's audio may come at another rate (24 kHz): the chirp it should hear, at that rate. */
    private var rxRate = rate
    private var rxTemplate = template

    @Volatile var active = false
        private set
    @Volatile private var started = false
    private var outLabel = "?"
    private var track: AudioTrack? = null
    private var writer: Thread? = null

    private val clicks = 4
    private val firstMs = 800L
    private val gapMs = 1200L
    private var due = LongArray(clicks)
    private val submitNs = LongArray(clicks)
    private val androidMs = DoubleArray(clicks)

    // The box's audio as it came back, with when each block arrived.
    private val lock = Any()
    private var rx = ShortArray(rate * 12)
    private var rxN = 0
    private val blockAt = ArrayList<Int>()
    private val blockNs = ArrayList<Long>()

    /** Remembered per output kind, for the split. */
    private val lastRest = HashMap<String, Double>()

    /** Opens the output now (so Bluetooth is awake), then waits for the box's audio to start. */
    fun arm(outputLabel: String?) {
        if (active) return
        val outs = player.outputs()
        val out = outs.firstOrNull { it.label == outputLabel } ?: outs.first()
        outLabel = out.label
        val min = AudioTrack.getMinBufferSize(rate, AF.CHANNEL_OUT_MONO, AF.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AF.Builder().setEncoding(AF.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AF.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(min, rate * 2 * 120 / 1000))
            .build()
        if (out.device != null) t.preferredDevice = out.device
        synchronized(lock) {
            rxN = 0
            blockAt.clear()
            blockNs.clear()
        }
        started = false
        active = true
        track = t
        t.play()
        writer = Thread({ writeLoop(t) }, "latency-out").apply { start() }
        report("measure: output $outLabel open. Hold the box's talk button ~7 s, box mic near that output, stay quiet")
        main.postDelayed(timeout, 30000)
    }

    private val timeout = Runnable {
        if (active && !started) {
            finish()
            report("measure: no audio from the box in 30 s, cancelled")
        }
    }

    /** Silence, with a chirp at each due time; blocking writes keep the output fed and awake. */
    private fun writeLoop(t: AudioTrack) {
        val buf = ShortArray(block)
        var written = 0L
        var next = 0
        var pos = -1           // position inside the chirp being played
        val ts = AudioTimestamp()
        val clickFrame = LongArray(clicks)
        while (active) {
            java.util.Arrays.fill(buf, 0)
            if (pos < 0 && started && next < clicks && System.nanoTime() >= due[next]) {
                pos = 0
                submitNs[next] = System.nanoTime()
                clickFrame[next] = written
                next++
            }
            if (pos >= 0) {
                val n = minOf(block, template.size - pos)
                System.arraycopy(template, pos, buf, 0, n)
                pos += n
                if (pos >= template.size) pos = -1
            }
            val w = t.write(buf, 0, block)
            if (w <= 0) break
            written += w
            // Android's own view: when the latest chirp leaves the output, relative to when it was handed over.
            val i = next - 1
            if (i >= 0 && androidMs[i] == 0.0 && t.getTimestamp(ts) && ts.framePosition > 0) {
                val outNs = ts.nanoTime + (clickFrame[i] - ts.framePosition) * 1_000_000_000L / rate
                androidMs[i] = (outNs - submitNs[i]) / 1e6
            }
        }
    }

    /** The box's decoded audio (BLE binder thread). */
    fun feed(pcm: ShortArray, n: Int, r: Int) {
        if (!active) return
        if (r != rxRate) synchronized(lock) {
            rxRate = r
            rxTemplate = chirp(r)
            rx = ShortArray(r * 12)
        }
        val now = System.nanoTime()
        synchronized(lock) {
            if (rxN + n > rx.size) return
            blockAt.add(rxN)
            blockNs.add(now)
            System.arraycopy(pcm, 0, rx, rxN, n)
            rxN += n
        }
        if (!started) {
            for (i in 0 until clicks) {
                due[i] = now + (firstMs + i * gapMs) * 1_000_000L
                androidMs[i] = 0.0
            }
            started = true
            main.postDelayed({ if (active) analyse() }, firstMs + clicks * gapMs + 2500)
        }
    }

    /** The talk button came up. */
    fun turnEnded() {
        if (active && started) main.post { analyse() }
    }

    private fun finish() {
        active = false
        main.removeCallbacks(timeout)
        writer?.join(500)
        writer = null
        track?.let {
            try { it.stop() } catch (_: IllegalStateException) {}
            it.release()
        }
        track = null
    }

    private fun analyse() {
        if (!active) return
        val sent = (0 until clicks).count { submitNs[it] != 0L && due[it] <= System.nanoTime() }
        finish()
        val x: ShortArray
        val at: IntArray
        val ns: LongArray
        synchronized(lock) {
            x = rx.copyOf(rxN)
            at = blockAt.toIntArray()
            ns = blockNs.toLongArray()
        }
        Thread {
            val text = result(x, at, ns, sent)
            main.post { report(text) }
        }.start()
    }

    private fun result(x: ShortArray, at: IntArray, ns: LongArray, sent: Int): String {
        if (sent == 0) return "measure: button released before the first chirp (hold it ~7 s)"
        val peaks = findChirps(x)
        // When each chirp's first sample reached the phone: the arrival of the block holding it.
        val arrive = peaks.map { p ->
            var i = at.binarySearch(p)
            if (i < 0) i = -i - 2
            ns[i.coerceIn(0, ns.size - 1)]
        }
        // Each (chirp sent, chirp heard) pair votes for a loop delay; the one most pairs agree on wins.
        val cands = ArrayList<Double>()
        for (a in arrive) for (c in 0 until sent) {
            val ms = (a - submitNs[c]) / 1e6
            if (ms in 0.0..2500.0) cands.add(ms)
        }
        var best = -1.0
        var bestVotes = 0
        for (c in cands) {
            val v = cands.count { abs(it - c) <= 40 }
            if (v > bestVotes) { bestVotes = v; best = c }
        }
        if (bestVotes < 2) {   // one chirp alone can pair with the wrong send (they're 1.2 s apart)
            return "measure on $outLabel: fewer than 2 chirps heard (${peaks.size} found). Put the box mic right next " +
                "to the output, turn its volume up, and stay quiet"
        }
        val agree = cands.filter { abs(it - best) <= 40 }
        val loop = agree.average()
        val spread = agree.max() - agree.min()
        val andr = androidMs.take(sent).filter { it > 0 }.let { if (it.isEmpty()) Double.NaN else it.average() }
        val rest = loop - andr
        val kind = when {
            outLabel.startsWith("Bluetooth") -> "bt"
            else -> "local"
        }
        if (!rest.isNaN()) lastRest[kind] = rest
        val sb = StringBuilder()
        sb.append("measure on $outLabel: loop %.0f ms (%d/%d chirps, spread %.0f ms)".format(loop, agree.size, sent, spread))
        if (!andr.isNaN()) sb.append("\n  = Android output %.0f ms + box/BLE/hidden %.0f ms".format(andr, rest))
        val local = lastRest["local"]
        val bt = lastRest["bt"]
        if (local != null && bt != null) {
            sb.append("\n  box+BLE ≈ %.0f ms (speaker run); earbuds' hidden delay ≈ %.0f ms".format(local, bt - local))
        } else if (kind == "bt") {
            sb.append("\n  run it on Phone speaker too, to split box+BLE from the earbuds")
        }
        return sb.toString()
    }

    /** Sample indexes where a chirp starts: normalised cross-correlation peaks, at least 400 ms apart. */
    private fun findChirps(x: ShortArray): List<Int> {
        val template = rxTemplate
        val rate = rxRate
        val m = template.size
        if (x.size < m) return emptyList()
        var tE = 0.0
        for (v in template) tE += v.toDouble() * v
        val score = DoubleArray(x.size - m)
        var wE = 0.0
        for (j in 0 until m) wE += x[j].toDouble() * x[j]
        for (i in score.indices) {
            var s = 0.0
            for (j in 0 until m) s += x[i + j].toDouble() * template[j]
            score[i] = if (wE > 1e3) s / sqrt(wE * tE) else 0.0
            wE += x[i + m].toDouble() * x[i + m] - x[i].toDouble() * x[i]
        }
        val out = ArrayList<Int>()
        val gap = rate * 400 / 1000
        var i = 0
        while (i < score.size) {
            if (score[i] > 0.3) {   // the box's LC3 and filters leave ~0.4-0.5; noise stays under 0.2
                var b = i
                val end = minOf(score.size, i + gap)
                for (k in i until end) if (score[k] > score[b]) b = k
                out.add(b)
                i = b + gap
            } else i++
        }
        return out
    }

    /** A 25 ms rising chirp, 700 Hz to 3.5 kHz, Hann-windowed: easy to find in the box's audio, hard to fake. */
    private fun chirp(rate: Int): ShortArray {
        val n = rate * 25 / 1000
        val f0 = 700.0
        val f1 = 3500.0
        val dur = n.toDouble() / rate
        return ShortArray(n) { i ->
            val t = i.toDouble() / rate
            val ph = 2 * PI * (f0 * t + (f1 - f0) * t * t / (2 * dur))
            val w = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
            (sin(ph) * w * 0.9 * 32767).toInt().toShort()
        }
    }
}
