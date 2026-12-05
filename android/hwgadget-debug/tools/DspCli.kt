// The app's mic chain (src/com/hwgadget/debug/Dsp.kt) on a PC, for trying modules on recorded WAVs:
//   DspCli in.wav out.wav [settings]      settings: DspSettings.encode() form, e.g. 1,100,1,12,1,6,1,-20,24,1
//   DspCli --selftest                     synthetic checks (filters, NS, AGC, limiter, alignment)
// Built with tools/dsp-cli.sh.
import com.hwgadget.debug.Dsp
import com.hwgadget.debug.DspSettings
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

fun readWav(f: File): Pair<ShortArray, Int> {
    val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    b.position(12)
    var rate = 16000
    var ch = 1
    while (b.remaining() >= 8) {
        val id = ByteArray(4).also { b.get(it) }.toString(Charsets.US_ASCII)
        val len = b.int
        if (id == "fmt ") {
            val p = b.position()
            b.short
            ch = b.short.toInt()
            rate = b.int
            b.position(p + len)
        } else if (id == "data") {
            val n = minOf(len, b.remaining()) / 2 / ch
            val out = ShortArray(n) { val v = b.short; repeat(ch - 1) { b.short }; v }
            return out to rate
        } else b.position(b.position() + len + (len and 1))
    }
    error("no data chunk")
}

fun writeWav(f: File, pcm: ShortArray, rate: Int) {
    val b = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    b.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVE".toByteArray())
    b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    b.put("data".toByteArray()).putInt(pcm.size * 2)
    for (v in pcm) b.putShort(v)
    f.writeBytes(b.array())
}

fun rmsDb(x: ShortArray, from: Int = 0, to: Int = x.size): Double {
    var e = 0.0
    for (i in from until to) e += x[i].toDouble() * x[i]
    return 10 * log10(e / (to - from).coerceAtLeast(1) / (32768.0 * 32768) + 1e-12)
}

fun peakDb(x: ShortArray) = 20 * log10((x.maxOfOrNull { abs(it.toInt()) } ?: 0) / 32768.0 + 1e-9)

fun tone(rate: Int, hz: Double, secs: Double, amp: Double) =
    ShortArray((rate * secs).toInt()) { (amp * 32767 * sin(2 * PI * hz * it / rate)).toInt().toShort() }

var fails = 0
fun check(name: String, ok: Boolean, detail: String) {
    println("%-4s %-44s %s".format(if (ok) "ok" else "FAIL", name, detail))
    if (!ok) fails++
}

fun selftest() {
    for (rate in listOf(16000, 24000)) {
        println("-- $rate Hz")
        val off = DspSettings(hpf = false, ns = false, presence = false, agc = false, limiter = false)
        // Alignment and transparency: everything off is the identity; limiter-only keeps a quiet signal and its timing.
        val t = tone(rate, 1000.0, 0.5, 0.3)
        val id = Dsp.Chain(rate, off).processAll(t)
        check("all off = identity", id.contentEquals(t), "")
        val lim = Dsp.Chain(rate, off.copy(limiter = true)).processAll(t)
        val maxErr = t.indices.maxOf { abs(t[it] - lim[it]) }
        check("limiter: quiet signal untouched, aligned", maxErr <= 1, "max err $maxErr")
        // HPF 100 Hz: 50 Hz down >= 10 dB, 1 kHz within 0.5 dB.
        val hp = off.copy(hpf = true, hpfHz = 100)
        val lo = Dsp.Chain(rate, hp).processAll(tone(rate, 50.0, 1.0, 0.3))
        val mid = Dsp.Chain(rate, hp).processAll(tone(rate, 1000.0, 1.0, 0.3))
        val ref = rmsDb(tone(rate, 1000.0, 1.0, 0.3), rate / 2)
        check("hpf: 50 Hz cut", ref - rmsDb(lo, rate / 2) > 10, "%.1f dB down".format(ref - rmsDb(lo, rate / 2)))
        check("hpf: 1 kHz passes", abs(ref - rmsDb(mid, rate / 2)) < 0.5, "%.2f dB".format(rmsDb(mid, rate / 2) - ref))
        // Presence +6: 6 kHz up ~5-6 dB, 300 Hz within 0.5 dB.
        val pr = off.copy(presence = true, presenceDb = 6)
        val hi = Dsp.Chain(rate, pr).processAll(tone(rate, 6000.0, 1.0, 0.1))
        val low = Dsp.Chain(rate, pr).processAll(tone(rate, 300.0, 1.0, 0.1))
        val r6 = rmsDb(tone(rate, 6000.0, 1.0, 0.1), rate / 2)
        val r3 = rmsDb(tone(rate, 300.0, 1.0, 0.1), rate / 2)
        check("presence: 6 kHz boosted", rmsDb(hi, rate / 2) - r6 in 4.5..6.5, "%+.1f dB".format(rmsDb(hi, rate / 2) - r6))
        check("presence: 300 Hz flat", abs(rmsDb(low, rate / 2) - r3) < 0.5, "%+.2f dB".format(rmsDb(low, rate / 2) - r3))
        // Limiter: a +6 dB-over square-ish burst stays under -1 dBFS.
        val loud = ShortArray(rate) { if ((it / 40) % 2 == 0) 32767 else -32768 }
        val lout = Dsp.Chain(rate, off.copy(limiter = true)).processAll(loud)
        check("limiter: ceiling -1 dBFS", peakDb(lout) <= -0.9, "peak %.2f dBFS".format(peakDb(lout)))
        // NS: 1 s noise then noise + tone; noise falls >= 8 dB, the tone stays within 2 dB.
        val rnd = Random(1)
        val noise = ShortArray(rate * 3) { (rnd.nextGaussian() * 300).toInt().toShort() }
        val mix = ShortArray(noise.size) { i ->
            val s = if (i >= rate * 2) 0.2 * 32767 * sin(2 * PI * 700 * i / rate) else 0.0
            (noise[i] + s).toInt().toShort()
        }
        val ns = Dsp.Chain(rate, off.copy(ns = true, nsDb = 12)).processAll(mix)
        val nDown = rmsDb(mix, rate, rate * 2) - rmsDb(ns, rate, rate * 2)
        val sDiff = rmsDb(ns, rate * 2 + rate / 4, rate * 3) - rmsDb(mix, rate * 2 + rate / 4, rate * 3)
        check("ns: steady noise reduced", nDown >= 8, "%.1f dB down".format(nDown))
        check("ns: tone kept", abs(sDiff) < 2, "%+.2f dB".format(sDiff))
        // AGC: speech-like bursts at -40 dBFS come up near -20; the quiet gaps aren't pumped past +3 dB over the
        // bursts' gain-free floor... check the burst level only.
        val bursts = ShortArray(rate * 4) { i ->
            val on = (i / (rate / 2)) % 2 == 0
            ((if (on) 0.01 * 32767 * 1.414 * sin(2 * PI * 500 * i / rate) else 0.0) + rnd.nextGaussian() * 5).toInt().toShort()
        }
        val ag = Dsp.Chain(rate, off.copy(agc = true, agcTargetDb = -20, agcMaxDb = 24)).processAll(bursts)
        val last = rmsDb(ag, rate * 3, rate * 3 + rate / 2)
        check("agc: -40 dBFS bursts toward -20", last in -23.0..-17.0, "last burst %.1f dBFS".format(last))
    }
    println(if (fails == 0) "all passed" else "$fails failed")
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--selftest") return selftest()
    if (args.size < 2) {
        println("DspCli in.wav out.wav [settings] | --selftest")
        return
    }
    val (pcm, rate) = readWav(File(args[0]))
    val s = if (args.size > 2) DspSettings.decode(args[2]) else DspSettings()
    val t0 = System.nanoTime()
    val out = Dsp.Chain(rate, s).processAll(pcm)
    val ms = (System.nanoTime() - t0) / 1e6
    writeWav(File(args[1]), out, rate)
    println("${args[0]}: $rate Hz, %.2f s; chain: ${s.describe()}; %.0f ms (%.0fx real time)"
        .format(pcm.size.toDouble() / rate, ms, pcm.size * 1000.0 / rate / ms))
    println("  in : rms %.1f dBFS, peak %.1f dBFS | %s".format(rmsDb(pcm), peakDb(pcm), Dsp.bandReport(pcm, rate)))
    println("  out: rms %.1f dBFS, peak %.1f dBFS | %s".format(rmsDb(out), peakDb(out), Dsp.bandReport(out, rate)))
}

fun Random.nextGaussian(): Double {
    val u = nextDouble().coerceAtLeast(1e-12)
    val v = nextDouble()
    return sqrt(-2 * kotlin.math.ln(u)) * kotlin.math.cos(2 * PI * v)
}
