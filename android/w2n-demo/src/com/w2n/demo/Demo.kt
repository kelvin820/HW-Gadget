package com.w2n.demo

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The demo's one flow: a take from the chosen input -> (the model) -> the chosen output on the chosen device.
 *
 * Inputs: the box (hold its talk button: LC3 over BLE, as in HW-Gadget), the phone's mic, or a headset's mic
 * (wired if one is plugged in, else the Bluetooth headset over its call link). Outputs: the raw whisper, the
 * converted voice, or both back to back (A/B). Lives as long as the process (one per app); Compose state for the UI.
 */
class Demo(ctx: Context) : GadgetBle.Listener {
    enum class Input(val label: String) { BOX("盒子"), PHONE("手機"), HEADSET("耳機") }
    enum class Output(val label: String) { RAW("原始耳語"), W2N("模型轉換"), AB("A/B 對比") }

    class Take(val id: Int, val input: Input, val src: File, val seconds: Double, val inDb: Double) {
        var out by mutableStateOf<File?>(null)
        var convertMs by mutableStateOf(0L)
        var detail by mutableStateOf("")
        var error by mutableStateOf<String?>(null)
        /** Converted live (played while spoken); detail says how late. */
        var live = false
        val rtf get() = if (seconds > 0 && convertMs > 0) convertMs / 1000.0 / seconds else 0.0
    }

    private val app = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("w2n", Context.MODE_PRIVATE)
    private val work = Executors.newSingleThreadExecutor { Thread(it, "w2n-engine") }
    val ble = GadgetBle(app, this)
    val mic = PhoneMic(app)
    private val player = Player(app)

    // ---- settings (persisted)
    var input by mutableStateOf(Input.valueOf(prefs.getString("input", Input.BOX.name)!!))
        private set
    var output by mutableStateOf(Output.valueOf(prefs.getString("output", Output.AB.name)!!))
        private set
    var outDeviceLabel by mutableStateOf(prefs.getString("out_dev", "System default")!!)
        private set
    var threads by mutableStateOf(prefs.getInt("threads", 4))
        private set
    var levelMatch by mutableStateOf(prefs.getBoolean("level_match", true))
        private set
    var trimClickMs by mutableStateOf(prefs.getInt("trim_ms", 260))
        private set
    /** Live mode: the converted voice plays while the user is still talking (for a listener on the earbuds). */
    var liveMode by mutableStateOf(prefs.getBoolean("live", false))
        private set

    fun chooseLive(v: Boolean) { if (!recording) { liveMode = v; prefs.edit().putBoolean("live", v).apply() } }

    // ---- live state
    var modelState by mutableStateOf("模型載入中…")
        private set
    var modelReady by mutableStateOf(false)
        private set
    var boxState by mutableStateOf("盒子未連線")
        private set
    var boxReady by mutableStateOf(false)
        private set
    var recording by mutableStateOf(false)
        private set
    var recStart = 0L
        private set
    var status by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var progress by mutableStateOf(0f)
        private set
    var playing by mutableStateOf<String?>(null)
        private set
    val takes = mutableStateListOf<Take>()
    val log = mutableStateListOf<String>()

    private var engine: W2nEngine? = null
    val modelDir: File = File(app.getExternalFilesDir(null), "models/w2n_c3")
    private val takeDir = File(app.getExternalFilesDir(null), "takes")
    private var nextId = 1

    /** Off = leave the box alone (drop the link, no scan, no auto-reconnect) so other apps/testers can use it. */
    var boxLink by mutableStateOf(prefs.getBoolean("box_link", true))
        private set

    fun chooseBoxLink(v: Boolean) {
        if (recording) return
        boxLink = v; prefs.edit().putBoolean("box_link", v).apply()
        if (v) connectBox() else {
            ble.disconnect()
            boxState = "已斷線：盒子讓給其他測試使用"
            log("box link off")
        }
    }

    // ---- target voice: the shipped one or an enrolled voiceprint (Voices.kt)

    private val voices = Voices(File(app.getExternalFilesDir(null), "voices"))
    val voiceList = mutableStateListOf<Voices.Voice>().apply { addAll(voices.list()) }
    /** "default" = spk.bin, else a Voices id. */
    var voiceId by mutableStateOf(prefs.getString("voice", "default")!!)
        private set
    val voiceName get() = voiceList.firstOrNull { it.id == voiceId }?.name ?: "預設（開發者）"

    fun chooseVoice(id: String) {
        if (recording) return
        voiceId = if (id == "default" || voiceList.any { it.id == id }) id else "default"
        prefs.edit().putString("voice", voiceId).apply()
        applyVoice()
        log("voice: $voiceName")
    }

    /** Sets the engine's target (on the engine thread, so never in the middle of a convert). */
    private fun applyVoice() {
        val emb = voiceList.firstOrNull { it.id == voiceId }?.emb
        work.execute { engine?.let { it.spk = emb ?: it.defaultSpk } }
    }

    fun deleteVoice(id: String) {
        if (recording) return
        voices.delete(id)
        voiceList.removeAll { it.id == id }
        if (voiceId == id) chooseVoice("default")
    }

    val canEnroll get() = File(modelDir, Voices.ENCODER).isFile

    /** Enrollment: the takes (any input, several presses) collect normal-voice speech instead of being converted. */
    var enrolling by mutableStateOf(false)
        private set
    var enrollSeconds by mutableStateOf(0.0)
        private set
    var enrollBusy by mutableStateOf(false)
        private set
    private val enrollParts = ArrayList<ShortArray>()

    fun startEnroll() {
        if (recording || enrollBusy) return
        enrollParts.clear(); enrollSeconds = 0.0; enrolling = true
        status = "聲紋錄製：用平常的聲音（不要耳語）唸下面的文字"
    }

    fun cancelEnroll() {
        if (enrollBusy) return
        enrolling = false; enrollParts.clear(); enrollSeconds = 0.0; status = ""
    }

    fun undoEnrollPart() {
        if (enrollBusy || enrollParts.isEmpty()) return
        enrollParts.removeAt(enrollParts.size - 1)
        enrollSeconds = enrollParts.sumOf { it.size } / 16000.0
    }

    private fun addEnrollPart(pcm16: ShortArray) {
        val sp = Voices.speechOnly(pcm16)
        if (sp.size < 16000) { status = "這段幾乎沒有聲音，再唸一次"; return }
        enrollParts.add(sp)
        enrollSeconds = enrollParts.sumOf { it.size } / 16000.0
        status = if (enrollSeconds >= Voices.TARGET_S) "夠了，可以按「完成」" else "已收到 %.0f 秒，繼續唸".format(enrollSeconds)
        log("enroll: +%.1f s speech (%.1f s total)".format(sp.size / 16000.0, enrollSeconds))
    }

    fun finishEnroll(name: String) {
        if (enrollBusy || enrollSeconds < Voices.MIN_S) return
        enrollBusy = true; status = "計算聲紋中…（載入聲紋模型要幾秒）"
        val all = ShortArray(enrollParts.sumOf { it.size }).also { a ->
            var k = 0
            for (p in enrollParts) { System.arraycopy(p, 0, a, k, p.size); k += p.size }
        }
        val n = name.trim().ifEmpty { "聲紋 ${voiceList.size + 1}" }
        work.execute {
            try {
                val t0 = System.nanoTime()
                val emb = Voices.embed(modelDir, all, threads)
                val ms = (System.nanoTime() - t0) / 1_000_000
                val v = voices.save(n, emb, all)
                val toDefault = engine?.let { Voices.cos(emb, it.defaultSpk) }
                log("enrolled \"$n\": %.1f s speech, %d ms; cos to default %.2f".format(all.size / 16000.0, ms, toDefault ?: 0.0))
                post {
                    voiceList.add(v)
                    enrolling = false; enrollBusy = false; enrollParts.clear(); enrollSeconds = 0.0
                    chooseVoice(v.id)
                    status = "聲紋「$n」完成（%.1f 秒），已切換成這個聲音".format(ms / 1000.0)
                }
            } catch (t: Throwable) {
                log("enroll failed: $t")
                post { enrollBusy = false; status = "聲紋計算失敗：${t.message}" }
            }
        }
    }

    init {
        loadModel()
        if (input == Input.BOX && boxLink) connectBox()
        else if (!boxLink) boxState = "已斷線：盒子讓給其他測試使用"
    }

    /** Bluetooth permission refused: say so instead of crashing in the scan. */
    fun connectBox(rescan: Boolean = false) {
        if (!boxLink) return
        try {
            if (rescan) ble.rescan() else ble.connect()
        } catch (e: SecurityException) {
            boxState = "沒有藍牙權限：到系統設定把「附近的裝置」權限打開"
        }
    }

    fun chooseInput(v: Input) {
        if (recording) return
        input = v; prefs.edit().putString("input", v.name).apply()
        if (v == Input.BOX && !ble.isWanted) connectBox()
    }

    fun chooseOutput(v: Output) { output = v; prefs.edit().putString("output", v.name).apply() }
    fun chooseOutDevice(label: String) { outDeviceLabel = label; prefs.edit().putString("out_dev", label).apply() }
    fun chooseLevelMatch(v: Boolean) { levelMatch = v; prefs.edit().putBoolean("level_match", v).apply() }
    fun chooseTrimClick(ms: Int) { trimClickMs = ms; prefs.edit().putInt("trim_ms", ms).apply() }
    fun chooseThreads(n: Int) {
        if (n == threads) return
        threads = n; prefs.edit().putInt("threads", n).apply()
        loadModel()
    }

    fun outputs() = player.outputs()
    private fun outDevice(): AudioDeviceInfo? = player.outputs().firstOrNull { it.label == outDeviceLabel }?.device

    fun loadModel() {
        modelReady = false
        work.execute {
            engine?.close(); engine = null
            val miss = W2nEngine.missing(modelDir)
            if (miss.isNotEmpty()) {
                post { modelState = "找不到模型檔（${miss.joinToString()}）：請在電腦執行 tools/push-models.ps1" }
                return@execute
            }
            post { modelState = "模型載入中…" }
            val t0 = System.nanoTime()
            try {
                val e = W2nEngine.load(modelDir, threads)
                engine = e
                post { applyVoice() }
                val ms = (System.nanoTime() - t0) / 1_000_000
                post { modelState = "${e.label} · ${threads} 執行緒 · 載入 ${ms} ms"; modelReady = true }
                log("model loaded in $ms ms from $modelDir")
            } catch (t: Throwable) {
                post { modelState = "模型載入失敗：${t.message}" }
                log("model load failed: $t")
            }
        }
    }

    // ---- phone / headset mic: hold the on-screen button

    /** Press: start recording from the phone's or the headset's mic. False (and status says why) if it can't. */
    fun micDown(): Boolean {
        if (recording || input == Input.BOX) return false
        stopPlayback()
        val btHeadset = input == Input.HEADSET && mic.wiredInput() == null
        val lv = liveBegin(input, call = btHeadset)
        mic.onPcm = lv?.let { l -> { b: ShortArray, n: Int -> l.push(b.copyOf(n), 16000) } }
        val ok = if (input == Input.PHONE) mic.start()
        else if (!btHeadset) mic.start(useWired = true)
        else mic.start(useHeadset = true)
        if (!ok) {
            mic.onPcm = null; lv?.end(); live = null
            status = "沒有偵測到耳機麥克風（藍牙耳機要開著通話功能，或插有線耳機）"
            return false
        }
        recording = true; recStart = System.nanoTime(); status = if (lv != null) "即時轉換中…" else "錄音中…"
        return true
    }

    fun micUp() {
        if (!recording || input == Input.BOX) return
        recording = false
        val pcm = mic.stop()
        mic.onPcm = null
        live?.let { it.end(); live = null; return }
        mic.error?.let { status = it; return }
        process(pcm, mic.rate, if (mic.headset || mic.wired) Input.HEADSET else Input.PHONE, trimMs = 0)
    }

    fun headsetLabel(): String = mic.wiredName() ?: mic.headsetName() ?: "沒偵測到耳機（藍牙或有線）"

    // ---- the box (GadgetBle.Listener)

    /**
     * What the frame shows while a take is being recorded: (receiving, seconds, level dBFS, which input);
     * null when not recording. Box: audio counts as arriving while its byte count grew in the last 0.3 s.
     * Mic: once its (headset) link is up and it reads a level.
     */
    data class InStatus(val receiving: Boolean, val seconds: Double, val db: Double, val what: String)

    @Volatile private var fileFeed = false
    private var lastBytes = -1
    private var lastGrowNs = 0L

    fun inputStatus(): InStatus? {
        if (!recording) return null
        val now = System.nanoTime()
        if (fileFeed) return InStatus(true, (now - recStart) / 1e9, -30.0, "測試檔")
        val c = capture
        if (boxTurn || c != null) {
            val b = c?.bytes ?: 0
            if (b != lastBytes && b > 0) { lastBytes = b; lastGrowNs = now }
            return InStatus(b > 0 && now - lastGrowNs < 300_000_000L, c?.seconds ?: 0.0, c?.levelDb ?: -90.0, "盒子")
        }
        lastBytes = -1
        val what = if (input == Input.PHONE) "手機麥克風" else "耳機麥克風"
        return InStatus(mic.ready && mic.levelDb > -89.0, (now - recStart) / 1e9, mic.levelDb, what)
    }

    @Volatile private var capture: Capture? = null
    private var boxTurn = false

    override fun onState(text: String, connected: Boolean) {
        boxState = if (boxLink) zh(text) else "已斷線：盒子讓給其他測試使用"
        if (!connected) boxReady = false
    }

    override fun onReady(name: String, captureFormats: String) {
        boxReady = true
        log("box ready: $name ($captureFormats)")
    }

    override fun onGesture(down: Boolean) {
        if (!down) return
        if (input != Input.BOX) { log("box button pressed, but the input is ${input.label}"); }
        stopPlayback()
        boxTurn = true
        capture = null
        recording = true; recStart = System.nanoTime(); status = "盒子錄音中…"
    }

    override fun onFormat(fmt: AudioFormat) {
        if (fmt.type == Mg.TYPE_AUDIO_QUEUE) return
        if (!boxTurn) return
        val c = Capture(fmt).also { if (!it.decodable) log("can't decode $fmt") }
        liveBegin(Input.BOX, false)?.let { l ->
            c.onPcm = { p, n -> l.push(p.copyOf(n), fmt.rate) }
            status = "盒子即時轉換中…"
        }
        capture = c
    }

    override fun onData(payload: ByteArray) { capture?.feed(payload) }

    override fun onStopMic() {
        val c = capture
        capture = null
        boxTurn = false
        recording = false
        ble.endTurn()
        live?.let { l -> c?.onPcm = null; c?.close(); l.end(); live = null; return }
        if (c == null) { status = "沒收到盒子的聲音"; return }
        val pcm = c.samples(); val rate = c.fmt.rate
        c.close()
        process(pcm, rate, Input.BOX, trimMs = trimClickMs)
    }

    override fun onAudioQueue(payload: ByteArray) {}
    override fun onLog(line: String) { log(line) }

    // ---- live mode: the conversion plays while the user is still talking

    /**
     * One live take: input blocks go to the engine's Stream on the engine thread as they arrive, the converted
     * audio goes straight to LiveOut. lag = how far the converted audio is behind the input when it comes out
     * (input pushed so far, which runs in real time, minus audio produced), i.e. the algorithmic + compute delay,
     * not counting the output device's own buffer (A2DP adds ~0.5 s).
     */
    private inner class Live(val from: Input, call: Boolean) {
        private val q = java.util.concurrent.LinkedBlockingQueue<ShortArray>()
        private val endMark = ShortArray(0)
        private val src = java.io.ByteArrayOutputStream()
        private var out = FloatArray(16000 * 8)
        private var nOut = 0
        @Volatile private var pushed = 0L
        private var lagSum = 0.0; private var lagN = 0; private var lagMax = 0.0
        private var tRelease = 0L
        private val player = LiveOut(outDevice(), call) { log("live: first audio out") }

        fun start(e: W2nEngine) = work.execute {
            val st = e.Stream { a ->
                val lag = (pushed - nOut) / 16.0
                lagSum += lag; lagN++; lagMax = maxOf(lagMax, lag)
                if (nOut + a.size > out.size) out = out.copyOf(maxOf(out.size * 2, nOut + a.size))
                System.arraycopy(a, 0, out, nOut, a.size); nOut += a.size
                player.push(ShortArray(a.size) { softClip(a[it] * LIVE_GAIN) })
            }
            try {
                while (true) {
                    val b = q.take()
                    if (b === endMark) { st.feed(ShortArray(0), final = true); break }
                    st.feed(b)
                }
            } catch (t: Throwable) {
                log("live failed: $t"); post { status = "即時轉換失敗：${t.message}" }
            }
            player.finish()
            val tail = (System.nanoTime() - tRelease) / 1_000_000
            log("live take: %.2f s, lag avg %.0f ms max %.0f ms, %d ms after release · %s".format(
                pushed / 16000.0, if (lagN > 0) lagSum / lagN else 0.0, lagMax, tail, st.timing))
            val pcm = synchronized(src) { src.toByteArray() }.let { b ->
                ShortArray(b.size / 2).also { java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
            }
            val conv = out.copyOf(nOut)
            post { saveLive(from, pcm, conv, lagSum / maxOf(1, lagN), lagMax, tail) }
        }

        /** A block of input at rate (any thread). */
        fun push(x: ShortArray, rate: Int) {
            val y = Audio.resample(x, rate, 16000)
            synchronized(src) { for (s in y) { src.write(s.toInt()); src.write(s.toInt() shr 8) } }
            pushed += y.size
            q.put(y)
        }

        fun end() { tRelease = System.nanoTime(); q.put(endMark) }
    }

    private var live: Live? = null

    /** Starts a live take if live mode is on and the model is there; true if it did. */
    private fun liveBegin(from: Input, call: Boolean): Live? {
        val e = engine ?: return null
        if (!liveMode || enrolling) return null
        return Live(from, call).also { live = it; it.start(e) }
    }

    private fun saveLive(from: Input, pcm: ShortArray, conv: FloatArray, lagAvg: Double, lagMax: Double, tail: Long) {
        if (pcm.size < 16000 / 4) { status = "太短了，再說一次"; return }
        val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        val src = File(takeDir, "${stamp}_${from.name.lowercase()}_src.wav")
        Wav.write(src, pcm, 16000)
        val out = File(takeDir, "${stamp}_${from.name.lowercase()}_w2n.wav")
        Wav.write(out, ShortArray(conv.size) { softClip(conv[it] * LIVE_GAIN) }, 16000)
        val take = Take(nextId++, from, src, pcm.size / 16000.0, Audio.rmsDb(pcm))
        take.live = true
        take.out = out; take.convertMs = tail
        take.detail = "即時：輸出比輸入晚 平均 %.0f ms（最多 %.0f ms），放開後 %d ms 結束（不含耳機本身延遲）".format(lagAvg, lagMax, tail)
        takes.add(0, take)
        if (takes.size > 30) takes.removeAt(takes.size - 1)
        status = "即時：平均晚 %.0f ms".format(lagAvg)
    }

    private fun softClip(x: Float): Short {
        val a = kotlin.math.abs(x)
        val s = if (a <= 0.5f) x else kotlin.math.sign(x) * (0.5f + 0.5f * kotlin.math.tanh((a - 0.5f) / 0.5f))
        return (s * 32767f).toInt().coerceIn(-32768, 32767).toShort()
    }

    // ---- one take

    /**
     * A recorded 16 kHz WAV (e.g. a box corpus sentence pushed to files/test/) as if it were just spoken:
     * `adb shell am start -n com.w2n.demo/.MainActivity --es wav <path>`. For timing on the phone and for demos.
     * In live mode it is fed in 20 ms blocks at real-time pace, so the lag shown is the phone's real one.
     */
    fun takeFromFile(path: String) {
        val f = File(path)
        if (!f.isFile) { log("no such file: $path"); return }
        val pcm = Audio.resample(Wav.read(f), Wav.rate(f), 16000)
        val lv = liveBegin(Input.BOX, false)
        if (lv == null) { process(pcm, 16000, Input.BOX, trimMs = 0); return }
        fileFeed = true; recording = true; recStart = System.nanoTime(); status = "即時（檔案）…"
        Thread({
            val t0 = System.nanoTime()
            var k = 0
            while (k < pcm.size) {
                lv.push(pcm.copyOfRange(k, minOf(k + 320, pcm.size)), 16000)
                k += 320
                val due = t0 + k * 1_000_000_000L / 16000
                val now = System.nanoTime()
                if (due > now) Thread.sleep((due - now) / 1_000_000, ((due - now) % 1_000_000).toInt())
            }
            lv.end()
            post { recording = false; live = null; fileFeed = false }
        }, "w2n-file-feed").start()
    }

    private fun process(pcmIn: ShortArray, rate: Int, from: Input, trimMs: Int) {
        var pcm = Audio.trimTail(pcmIn, rate, trimMs)
        pcm = Audio.resample(pcm, rate, 16000)
        if (enrolling) { addEnrollPart(pcm); return }
        if (pcm.size < 16000 / 2) { status = "太短了（%.2f 秒），再說一次".format(pcm.size / 16000.0); return }
        val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        val src = File(takeDir, "${stamp}_${from.name.lowercase()}_src.wav")
        Wav.write(src, pcm, 16000)
        val take = Take(nextId++, from, src, pcm.size / 16000.0, Audio.rmsDb(pcm))
        takes.add(0, take)
        if (takes.size > 30) takes.removeAt(takes.size - 1)
        if (output == Output.RAW) {
            status = "播放原始耳語"
            play(take, false)
            convert(take, playAfter = false)
        } else convert(take, playAfter = true)
    }

    private fun convert(take: Take, playAfter: Boolean) {
        val e = engine
        if (e == null) {
            take.error = "模型沒載入"
            if (playAfter) { status = "模型沒載入：先播原始耳語"; play(take, false) }
            return
        }
        busy = true; progress = 0f
        if (playAfter) status = "轉換中…"
        val pcm = Wav.read(take.src)
        work.execute {
            try {
                val tm = W2nEngine.Timing()
                val t0 = System.nanoTime()
                val wav = e.convert(pcm, tm) { p -> post { progress = p } }
                val ms = (System.nanoTime() - t0) / 1_000_000
                val y = if (levelMatch) Audio.matchLevel(wav, -23.0) else peakNorm(wav)
                val out = File(take.src.path.replace("_src.wav", "_w2n.wav"))
                Wav.write(out, Audio.toShort(y), 16000)
                log("take ${take.id}: %.2f s converted in %d ms (RTF %.2f) · %s · voice %s".format(take.seconds, ms, ms / 1000.0 / take.seconds, tm, voiceName))
                post {
                    take.out = out; take.convertMs = ms; take.detail = tm.toString()
                    busy = false
                    if (playAfter) play(take, output == Output.AB, convertedOnly = output == Output.W2N)
                    else if (status.startsWith("播放原始")) Unit
                }
            } catch (t: Throwable) {
                log("convert failed: $t")
                post { take.error = "轉換失敗：${t.message}"; busy = false; status = "轉換失敗：${t.message}" }
            }
        }
    }

    private fun peakNorm(x: FloatArray): FloatArray {
        var p = 1e-6f
        for (v in x) p = maxOf(p, kotlin.math.abs(v))
        return FloatArray(x.size) { x[it] * 0.9f / p }
    }

    /** Raw whisper as heard: level-matched (to the converted output's level) when that's on. */
    private fun rawForPlay(take: Take): ShortArray {
        val pcm = Wav.read(take.src)
        return if (levelMatch) Audio.toShort(Audio.matchLevel(Audio.toFloat(pcm), -23.0)) else pcm
    }

    /** ab: raw, 0.4 s of silence, then converted; convertedOnly: just the conversion; else just the raw take. */
    fun play(take: Take, ab: Boolean, convertedOnly: Boolean = false) {
        val conv = take.out?.let { Wav.read(it) }
        val pcm: ShortArray; val what: String
        when {
            convertedOnly && conv != null -> { pcm = conv; what = "播放：模型轉換" }
            ab && conv != null -> {
                val raw = rawForPlay(take)
                pcm = raw + ShortArray(16000 * 4 / 10) + conv; what = "播放：原始耳語 → 模型轉換"
            }
            else -> { pcm = rawForPlay(take); what = "播放：原始耳語" }
        }
        status = what
        playing = what
        player.play(pcm, 16000, outDevice())
        val ms = pcm.size * 1000L / 16000 + 150
        main.removeCallbacks(donePlaying)
        main.postDelayed(donePlaying, ms)
    }

    fun playRaw(take: Take) = play(take, false)
    fun playConverted(take: Take) = play(take, false, convertedOnly = true)

    private val donePlaying = Runnable { playing = null; if (status.startsWith("播放")) status = "" }

    fun stopPlayback() {
        player.stop(); main.removeCallbacks(donePlaying); playing = null
    }

    fun clearTakes() {
        takes.clear()
    }

    // ---- misc

    private fun post(r: () -> Unit) = main.post(r)

    fun log(line: String) { android.util.Log.i("W2N", line); post {
        log.add(0, SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + "  " + line)
        if (log.size > 200) log.removeAt(log.size - 1)
    } }

    companion object {
        /** The model's speech sits at ~-18.6 dBFS whatever the input level (box set): -4.4 dB -> ~-23 dBFS. */
        const val LIVE_GAIN = 0.6f
    }

    /** GadgetBle's states are English: the ones the user sees, in Chinese. */
    private fun zh(s: String) = when {
        s.startsWith("Ready") -> "盒子已連線：按住盒子的按鈕說話"
        s.startsWith("Scanning") -> "掃描盒子中…（盒子要在 debug 模式）"
        s.startsWith("Waiting for") -> "等待盒子（按一下盒子的按鈕喚醒它）…"
        s.startsWith("Connecting") -> "連線中…"
        s.startsWith("Connected, setting up") -> "已連上，設定中…"
        s.startsWith("Bluetooth is off") -> "藍牙沒開"
        s.startsWith("No DBG-") -> "找不到盒子：開機了嗎？是 debug 模式嗎？"
        s.startsWith("Disconnected") -> "盒子已斷線"
        else -> s
    }
}
