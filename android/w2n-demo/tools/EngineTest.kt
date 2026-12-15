// Runs the app's W2nEngine.kt on the PC (desktop ONNX Runtime) against export/verify_onnx.py's output for the same
// input and noise: the Kotlin port must match the Python reference. tools/engine-test.sh builds and runs it.
// usage: EngineTestKt <model dir> <case prefix>...   (each case: .pcm int16, .noise float32 [n,80], .ref float32)
import com.w2n.demo.W2nEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

fun main(args: Array<String>) {
    val eng = W2nEngine.load(File(args[0]), (System.getenv("THREADS") ?: "4").toInt(), System.getenv("SPIN") == "1")
    var worst = 0.0
    for (case in args.drop(1)) {
        val pb = File("$case.pcm").readBytes()
        val pcm = ShortArray(pb.size / 2).also { ByteBuffer.wrap(pb).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
        val noise = floats(File("$case.noise"))
        val ref = floats(File("$case.ref"))
        val tm = W2nEngine.Timing()
        eng.convert(pcm, tm, noiseIn = noise)   // warm-up
        val t0 = System.nanoTime()
        val out = eng.convert(pcm, tm, noiseIn = noise)
        val ms = (System.nanoTime() - t0) / 1_000_000
        var peak = 1e-9; var err = 0.0
        for (i in 0 until minOf(out.size, ref.size)) { peak = maxOf(peak, abs(ref[i].toDouble())); err = maxOf(err, abs((out[i] - ref[i]).toDouble())) }
        worst = maxOf(worst, err / peak)
        println("%s: len %d/%d  max rel err %.2e  %d ms for %.2f s (RTF %.2f)  %s".format(File(case).name, out.size, ref.size,
            err / peak, ms, pcm.size / 16000.0, ms / 1000.0 / (pcm.size / 16000.0), tm))

        // live mode: 20 ms blocks as spoken, against stream_ref.py (left 32, right 6, hop 4)
        val sref = File("$case.sref")
        if (sref.isFile) {
            val r2 = floats(sref)
            val got = ArrayList<Float>()
            val st = eng.Stream(noiseIn = noise) { a -> a.forEach { got.add(it) } }
            val s0 = System.nanoTime()
            var k = 0
            while (k < pcm.size) { st.feed(pcm.copyOfRange(k, minOf(k + 320, pcm.size))); k += 320 }
            st.feed(ShortArray(0), final = true)
            val sms = (System.nanoTime() - s0) / 1_000_000
            var pk = 1e-9; var er = 0.0
            for (i in 0 until minOf(got.size, r2.size)) { pk = maxOf(pk, abs(r2[i].toDouble())); er = maxOf(er, abs((got[i] - r2[i]).toDouble())) }
            worst = maxOf(worst, er / pk)
            println("  stream: len %d/%d  max rel err %.2e  %d ms (RTF %.2f)  %s".format(got.size, r2.size, er / pk, sms,
                sms / 1000.0 / (pcm.size / 16000.0), st.timing))
        }
    }
    eng.close()
    println(if (worst < 5e-3) "PASS" else "FAIL (worst %.2e)".format(worst))
}

private fun floats(f: File): FloatArray {
    val b = f.readBytes()
    return FloatArray(b.size / 4).also { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
}
