package com.hwgadget.debug

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's one connection and what it records, held by GadgetService so it lives on with the screen locked or the
 * activity gone; the activity only watches it (ui). Main thread, except onData.
 */
object Hub : GadgetBle.Listener {
    /** How much of a box take's end trimClick drops: the click sits ~0.21-0.23 s before the end, plus margin. */
    private const val TRIM_MS = 260

    interface Ui {
        fun onState(text: String, connected: Boolean)
        fun onLog(line: String)
        fun onFormatInfo(text: String)
        fun onCaptureStart()
        fun onCaptureEnd(text: String)
        fun onRecordings(newest: Recording?)
        fun onLatency(text: String)
    }

    private val main = Handler(Looper.getMainLooper())
    lateinit var ble: GadgetBle
        private set
    private lateinit var prefs: SharedPreferences
    private lateinit var recDir: File
    var ui: Ui? = null
    val recordings = mutableListOf<Recording>()
    var stateText = "Not connected"
        private set
    var stateConnected = false
        private set
    val logLines = ArrayDeque<String>()
    private var started = false

    var micGain = 50
        set(v) {
            field = v
            prefs.edit().putInt("mic_gain", v).apply()
            if (ble.isReady) ble.setMicGain(v)
        }

    /** Live monitoring: the turn's audio to headphones as it comes. */
    lateinit var monitor: Monitor
        private set
    /** The phone-side mic chain (Dsp.kt) for playback, export and (if monitorDsp) live monitoring. Raw is kept. */
    var dsp = DspSettings()
        set(v) {
            field = v
            prefs.edit().putString("dsp", v.encode()).apply()
        }
    /** The box's mic pair (debug image, box.mic): "both" averaged, "0" or "1" that mic alone. Sent on each connect. */
    /** Each mic slot's level (dBFS) and the mix in use, from the box's "box?" reply; null until one comes. */
    var micLevels by mutableStateOf<Triple<String, Float, Float>?>(null)
        private set

    /** Asks the box for its mic levels (the 设备 page's meter, a few times a second). */
    fun pollMicLevels() {
        if (ble.isReady) ble.console("box?", quiet = true)
    }

    private val micLine = Regex("""box mic=(\w+) l0=(-?[\d.]+) l1=(-?[\d.]+)""")

    private fun onConsoleLine(line: String) {
        val m = micLine.find(line)
        if (m != null) {
            micLevels = Triple(m.groupValues[1], m.groupValues[2].toFloat(), m.groupValues[3].toFloat())
            return
        }
        log("box: ${line.substringAfter(": ", line).take(120)}")
    }

    /** The box's AFE (box.afe off | ns | on), or "default" to leave the box's own choice. Sent at every connect. */
    var boxAfe = "default"
        set(v) {
            field = v
            prefs.edit().putString("box_afe", v).apply()
            // In call the box stays on NS whatever is picked here (only "on" adds AEC to it).
            if (!ble.isReady) return
            if (boxUse == "call") ble.console(if (v == "on") "box.afe on" else "box.afe ns")
            else if (v != "default") ble.console("box.afe $v")
        }

    /** The box's echo-canceller mode (box.afe mode sr_low | sr_high | voip_low | voip_high), "default" = the box's. */
    var boxAec = "default"
        set(v) {
            field = v
            prefs.edit().putString("box_aec", v).apply()
            if (ble.isReady && v != "default") ble.console("box.afe mode $v")
        }

    /**
     * What the box's mic is for: "asr" (AI 对话: boxAfe as picked, engine asrEngine) or "call" (远程麦克风, a person
     * listens: NS with NSNet2 at mix 100, which the user ranked best by ear but which eats whisper for ASR, CER
     * 48-77 %). The engine is RAM state on the box (back to webrtc at boot), so it's sent at every connect and switch;
     * a switch takes effect from the box's next take.
     */
    var boxUse by mutableStateOf("asr"); private set

    fun chooseBoxUse(v: String) {
        val was = boxUse
        boxUse = v
        prefs.edit().putString("box_use", v).apply()
        if (ble.isReady) sendBoxNs(leavingCall = was == "call" && v != "call")
    }

    /** The box's NS engine for "asr": "webrtc" (best Doubao CER) or "nsnet". */
    var asrEngine by mutableStateOf("webrtc"); private set

    fun chooseAsrEngine(v: String) {
        asrEngine = v
        prefs.edit().putString("asr_engine", v).apply()
        if (ble.isReady && boxUse == "asr") ble.console("box.afe engine $v")
    }

    /**
     * Gain on what the listener hears in "call" (the monitor), dB: NSNet2 also lowers the whisper itself by ~10-11 dB
     * (-32.5 -> -44.4 dBFS in quiet), so without it the other side hears a quieter voice. ASR and saved takes are raw.
     */
    var callGainDb by mutableStateOf(10); private set

    fun chooseCallGain(v: Int) {
        callGainDb = v
        prefs.edit().putInt("call_gain", v).apply()
    }

    /** Sends the AFE and engine for boxUse. leavingCall: undo call's forced NS when the ASR AFE is the box's default. */
    private fun sendBoxNs(leavingCall: Boolean = false) {
        if (boxUse == "call") {
            if (boxAfe != "on") ble.console("box.afe ns")   // "on" (NS + AEC) already includes NS
            ble.console("box.afe engine nsnet")
            ble.console("box.afe mix 100")
        } else {
            // "default" on the 1.43C debug image is off (raw), the ASR decision; only reset it if call changed it.
            if (boxAfe != "default") ble.console("box.afe $boxAfe") else if (leavingCall) ble.console("box.afe off")
            ble.console("box.afe engine $asrEngine")
        }
    }

    /** "board": the board's own choice (1.43C: MIC2 alone, near the mouth; averaging both comb-filters 2-7 kHz). */
    var boxMic = "board"
        set(v) {
            field = v
            prefs.edit().putString("box_mic2", v).apply()
            if (ble.isReady) ble.console("box.mic $v")
        }
    var monitorDsp = false
        set(v) {
            field = v
            prefs.edit().putBoolean("mon_dsp", v).apply()
        }

    /**
     * Cut the box's button click: the box records its own button release, ~0.22 s before a take ends (it sends a
     * little audio after the release). On, the last TRIM_MS of each box take is dropped, from the saved take and from
     * what Live streams (held back that long). In a whisper test the click alone cost the ASR ~7 points of CER.
     */
    var trimClick by mutableStateOf(true); private set

    fun chooseTrimClick(v: Boolean) {
        trimClick = v
        prefs.edit().putBoolean("trim_click", v).apply()
    }

    /** The chat's hold-to-talk mic: "phone" (the phone's own), "headset" (a Bluetooth headset's) or "wired" (a wired headset's; PhoneMic). */
    var talkMic by mutableStateOf("phone")
        private set

    fun chooseTalkMic(v: String) {
        talkMic = v
        prefs.edit().putString("talk_mic", v).apply()
    }

    /**
     * The phone-side mics' gain (phone, Bluetooth headset, wired headset; not the box's), dB, applied to each block as
     * it's recorded, before the monitor, Live and the saved take: -30..+12, 0 = as recorded.
     */
    var phoneMicGainDb by mutableStateOf(0); private set

    fun choosePhoneMicGain(v: Int) {
        phoneMicGainDb = v
        prefs.edit().putInt("phone_mic_gain", v).apply()
    }

    /**
     * The phone's own call processing on the phone and wired mics: the voice-call source plus the platform's echo
     * canceller, noise suppressor and AGC where offered. Off: the raw speech-recognition source. (The Bluetooth
     * headset is always on its call link, so always processed.)
     */
    var phoneMicCallFx by mutableStateOf(false); private set

    fun choosePhoneMicCallFx(v: Boolean) {
        phoneMicCallFx = v
        prefs.edit().putBoolean("phone_mic_fx", v).apply()
    }

    /** The headset mic's call link: "auto" (LE Audio if offered, else HFP), "le" or "hfp" (PhoneMic.headsetDevice). */
    var headsetLink by mutableStateOf("auto")
        private set

    fun chooseHeadsetLink(v: String) {
        headsetLink = v
        prefs.edit().putString("headset_link", v).apply()
    }

    /**
     * Monitors a phone-side take (the phone's or the headset's mic) like a box turn: starts the output (main
     * thread) and returns the sink for each recorded block (the mic's thread). call: the headset's mic, whose call
     * link the monitor then plays on.
     */
    fun monitorTake(rate: Int, call: Boolean, to: android.media.AudioDeviceInfo? = null): (ShortArray, Int) -> Unit {
        if (latency.active) return { _, _ -> }
        val chain = if (monitorDsp && dsp.anyOn) Dsp.Chain(rate, dsp) else null
        monitor.start(rate, call, to)?.let { log(it) }
        return { pcm, n ->
            if (chain == null) monitor.write(pcm, n) else chain.process(pcm, n).let { monitor.write(it, it.size) }
        }
    }

    fun monitorTakeEnd() {
        monitor.endTurn()?.let { log(it) }
    }

    /** Loopback delay measurement (Latency.kt); monitoring pauses while it runs. */
    lateinit var latency: Latency
        private set

    fun init(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        prefs = app.getSharedPreferences("hwgadget", Context.MODE_PRIVATE)
        recDir = File(app.filesDir, "recordings")
        Talk.init(app)
        ble = GadgetBle(app, this)
        ble.onConsoleLine = ::onConsoleLine
        monitor = Monitor(app)
        latency = Latency(app) { text ->
            text.lines().forEach { log(it) }
            ui?.onLatency(text)
        }
        micGain = prefs.getInt("mic_gain", 50)
        dsp = DspSettings.decode(prefs.getString("dsp", null))
        monitorDsp = prefs.getBoolean("mon_dsp", false)
        boxMic = prefs.getString("box_mic2", "board") ?: "board"   // new key: the old "both" default is dropped
        boxAfe = prefs.getString("box_afe", "default") ?: "default"
        boxAec = (prefs.getString("box_aec", "default") ?: "default").let { if (it == "voip_high") "default" else it }
        boxUse = prefs.getString("box_use", "asr") ?: "asr"
        asrEngine = prefs.getString("asr_engine", "webrtc") ?: "webrtc"
        callGainDb = prefs.getInt("call_gain", 10)
        trimClick = prefs.getBoolean("trim_click", true)
        talkMic = prefs.getString("talk_mic", "phone") ?: "phone"
        headsetLink = prefs.getString("headset_link", "auto") ?: "auto"
        phoneMicGainDb = prefs.getInt("phone_mic_gain", 0)
        phoneMicCallFx = prefs.getBoolean("phone_mic_fx", false)
        ble.bitrateKbps = prefs.getInt("bitrate", 32)
        ble.captureRate = prefs.getInt("rate", 16000)
        loadRecordings()
    }

    fun setFormat(rate: Int, kbps: Int) {
        ble.captureRate = rate
        ble.bitrateKbps = kbps
        prefs.edit().putInt("bitrate", kbps).putInt("rate", rate).apply()
        ble.applyCaptureFormat()
    }

    // ---- recordings ----

    private fun loadRecordings() {
        recordings.clear()
        recDir.listFiles { f -> f.name.endsWith(".wav") }?.sortedByDescending { it.lastModified() }?.forEach { f ->
            val meta = prefs.getString("meta_" + f.name, null)?.split("|")
            recordings.add(Recording(f, Wav.rate(f), ((f.length() - 44) / 2).toInt(), meta?.getOrNull(0) ?: "?",
                meta?.getOrNull(1)?.toDoubleOrNull() ?: 0.0, meta?.getOrNull(2)?.toIntOrNull() ?: 0,
                meta?.getOrNull(3)?.toDoubleOrNull() ?: 0.0, meta?.getOrNull(4)?.toIntOrNull() ?: 0,
                meta?.getOrNull(5) == "offline"))
        }
    }

    private fun save(prefix: String, c: Capture, wall: Double, offline: Boolean): Recording? {
        val trim = trimClick
        val pcm = if (trim) trimTail(c.samples(), c.fmt.rate) else c.samples()
        return saveRecording(prefix, pcm, c.fmt.rate,
            c.fmt.toString() + (if (offline) "" else " · mic ${when (boxMic) { "both" -> "avg"; "board" -> "board"; else -> boxMic }}") +
                if (trim) " · click cut" else "",
            wall, c.frames, if (trim) Capture.peakDbOf(pcm) else c.peakDb, offline)
    }

    /** The take without its last TRIM_MS (the button's click), faded out over the last 10 ms left. */
    private fun trimTail(pcm: ShortArray, rate: Int): ShortArray {
        val keep = pcm.size - rate * TRIM_MS / 1000
        if (keep <= rate / 10) return pcm   // too short to be speech plus a click: leave it
        val out = pcm.copyOf(keep)
        val fade = minOf(rate / 100, keep)
        for (i in 0 until fade) {
            val k = keep - fade + i
            out[k] = (out[k] * (fade - i).toFloat() / fade).toInt().toShort()
        }
        return out
    }

    /** A take from any source (the box, the phone's mic) into the recordings. */
    fun saveRecording(prefix: String, pcm: ShortArray, rate: Int, format: String, wall: Double, frames: Int,
                      peakDb: Double, offline: Boolean): Recording? {
        if (pcm.isEmpty()) return null
        val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        var f = File(recDir, "${prefix}_$stamp.wav")
        var k = 2
        while (f.exists()) f = File(recDir, "${prefix}_${stamp}_${k++}.wav")
        Wav.write(f, pcm, rate)
        val r = Recording(f, rate, pcm.size, format, wall, frames, peakDb, micGain, offline)
        prefs.edit().putString("meta_" + f.name,
            listOf(r.format, wall, frames, peakDb, micGain, if (offline) "offline" else "live").joinToString("|"))
            .apply()
        recordings.add(0, r)
        ui?.onRecordings(r)
        return r
    }

    fun delete(r: Recording) {
        r.file.delete()
        java.io.File(r.file.parentFile, r.file.nameWithoutExtension + ".ref.txt").delete()   // its CER reference text
        prefs.edit().remove("meta_" + r.file.name).apply()
        recordings.remove(r)
        ui?.onRecordings(null)
    }

    // ---- live turns ----

    @Volatile private var capture: Capture? = null
    var capturing = false
        private set
    val liveCapture get() = capture

    override fun onGesture(down: Boolean) {
        if (down) {
            abortClip("a live turn")
            Talk.stopPlayback()   // the user talks over the reply: stop it
            capturing = true
            capture = null   // its change_data_type comes next
            ui?.onCaptureStart()
        }
    }

    override fun onFormat(fmt: AudioFormat) {
        if (fmt.type == Mg.TYPE_AUDIO_QUEUE) {
            clipStreaming()
            return
        }
        ui?.onFormatInfo("Board sends: $fmt (${fmt.frameBytes} B frames)")
        if (capturing) {
            val c = Capture(fmt)
            if (!c.decodable) log("can't decode $fmt")
            if (latency.active) {
                c.onPcm = { pcm, n -> latency.feed(pcm, n, fmt.rate) }
            } else {
                // The chain adds ~35 ms (the noise suppressor's window, the limiter's look-ahead).
                val chain = if (monitorDsp && dsp.anyOn) Dsp.Chain(fmt.rate, dsp) else null
                // Call: make up for NSNet2's level drop on what the listener hears (Live and the saved take stay raw).
                val g = if (boxUse == "call" && callGainDb != 0) Math.pow(10.0, callGainDb / 20.0).toFloat() else 1f
                // Soft knee above -6 dBFS so a loud word after +10 dB rounds off instead of clipping hard.
                val toMonitor: (ShortArray, Int) -> Unit = if (g == 1f) monitor::write else { p, k ->
                    val y = ShortArray(k) { i ->
                        val x = p[i] * g / 32768f
                        val a = kotlin.math.abs(x)
                        val s = if (a <= 0.5f) x else kotlin.math.sign(x) * (0.5f + 0.5f * kotlin.math.tanh((a - 0.5f) / 0.5f))
                        (s * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    }
                    monitor.write(y, k)
                }
                // Live mode: the take also goes to the model as it's spoken.
                val live = Talk.liveBegin("box", fmt.rate, fmt.toString())
                // Live gets the take TRIM_MS late, so the end (the button's click) can be held back and dropped.
                val toLive: ((ShortArray, Int) -> Unit)? = if (!live) null
                    else if (trimClick) TailHold(fmt.rate * TRIM_MS / 1000) { p, k -> Talk.liveAudio(p, k, fmt.rate) }::push
                    else { p, k -> Talk.liveAudio(p, k, fmt.rate) }
                c.onPcm = { pcm, n ->
                    if (chain == null) toMonitor(pcm, n) else chain.process(pcm, n).let { toMonitor(it, it.size) }
                    toLive?.invoke(pcm, n)
                }
                monitor.start(fmt.rate)?.let { log(it) }
            }
            capture = c
        }
    }

    override fun onData(payload: ByteArray) {
        if (clipData(payload)) return
        capture?.feed(payload)   // binder thread; Data before button_down has no capture and is dropped
    }

    override fun onStopMic() {
        val c = capture
        capturing = false
        capture = null
        Talk.liveStop()   // first: the model starts its answer while the take is saved
        ble.endTurn()
        monitor.endTurn()?.let { log(it) }
        latency.turnEnded()
        if (c == null) {
            ui?.onCaptureEnd("Idle (no audio came)")
        } else {
            val wall = (System.nanoTime() - c.t0) / 1e9
            val r = save("ptt", c, wall, false)
            c.close()
            ui?.onCaptureEnd(if (r == null) "Idle (${c.bytes} B received, nothing decoded)"
                else "Saved %.2f s, %d frames%s".format(r.seconds, c.frames,
                    if (c.badNotifications > 0) ", ${c.badNotifications} bad notifications" else ""))
            if (r != null) log("utterance: %.2f s audio in %.2f s wall, %d frames, %d B".format(r.seconds, wall, c.frames, c.bytes))
            if (r != null) Talk.onRecording(r, "box")
        }
        if (clipsPending) main.postDelayed({ fetchClips() }, 500)
    }

    // ---- offline clips (mgcommands.h, Offline clips): presses while no phone was connected ----

    private var clipsPending = false
    private var clipCount = 0
    private var clipIndex = 0
    private var clipSaved = 0
    private var clipFmt: AudioFormat? = null
    private var clipExpected = 0
    private var clipBuf: ByteArrayOutputStream? = null
    private val clipLock = Any()

    private fun fetchClips() {
        if (!ble.isReady || capturing) {
            clipsPending = true
            return
        }
        clipsPending = false
        ble.send(Mg.CMD_AUDIO_QUEUE, Mg.AQ_STATUS)
    }

    override fun onAudioQueue(payload: ByteArray) {
        if (payload.size < 2) return
        when (payload[1].toInt() and 0xff) {
            Mg.AQ_STATUS -> if (payload.size >= 13) {
                clipCount = Mg.u16(payload, 11)
                if (clipCount > 0 && !capturing) {
                    log("board holds $clipCount offline clip(s): fetching")
                    clipIndex = 0
                    clipSaved = 0
                    requestClip()
                }
            }
            Mg.AQ_CLIP_INFO -> if (payload.size >= 13) {
                val codec = payload[4].toInt() and 0xff
                val bytes = (Mg.u16(payload, 9)) or (Mg.u16(payload, 11) shl 16)
                // The clip's own format (change_data_type's params 2-5), absent on older firmware.
                val fmtBytes = byteArrayOf(Mg.CMD_CHANGE_DATA_TYPE.toByte(), codec.toByte()) +
                    payload.copyOfRange(13, minOf(payload.size, 20))
                synchronized(clipLock) {
                    clipFmt = AudioFormat.parse(fmtBytes)
                    clipExpected = bytes
                    clipBuf = null
                }
                ble.send(Mg.CMD_AUDIO_QUEUE, Mg.AQ_READ_CLIP, clipIndex and 0xff, clipIndex shr 8)
            }
        }
    }

    private fun requestClip() {
        if (clipIndex >= clipCount) {
            if (clipSaved == clipCount) {
                ble.send(Mg.CMD_AUDIO_QUEUE, Mg.AQ_CLEAR)
                log("offline clips saved; board queue cleared")
            }
            return
        }
        ble.send(Mg.CMD_AUDIO_QUEUE, Mg.AQ_CLIP_INFO, clipIndex and 0xff, clipIndex shr 8)
    }

    /** [change_data_type, audio_queue]: the clip's bytes follow on Data. */
    private fun clipStreaming() {
        synchronized(clipLock) {
            if (clipFmt != null) clipBuf = ByteArrayOutputStream(clipExpected)
        }
    }

    /** Data for a clip download; false when it's not one. Binder thread. */
    private fun clipData(p: ByteArray): Boolean {
        synchronized(clipLock) {
            val b = clipBuf ?: return false
            b.write(p)
            if (b.size() >= clipExpected) {
                val all = b.toByteArray().copyOf(clipExpected)
                val fmt = clipFmt!!
                clipBuf = null
                clipFmt = null
                main.post { clipDone(fmt, all) }
            }
            return true
        }
    }

    private fun clipDone(fmt: AudioFormat, all: ByteArray) {
        val c = Capture(fmt)
        c.feedAll(all)
        val r = save("clip", c, 0.0, true)
        c.close()
        if (r != null) {
            clipSaved++
            log("offline clip ${clipIndex + 1}/$clipCount: %.2f s, $fmt".format(r.seconds))
        } else {
            log("offline clip ${clipIndex + 1}/$clipCount: ${all.size} B of $fmt, nothing decoded (kept on the board)")
        }
        clipIndex++
        requestClip()
    }

    private fun abortClip(why: String) {
        synchronized(clipLock) {
            if (clipBuf == null && clipFmt == null) return
            clipBuf = null
            clipFmt = null
        }
        clipsPending = true   // the device abandons the transfer for a live turn: start over afterwards
        log("clip download paused for $why")
    }

    // ---- connection ----

    override fun onState(text: String, connected: Boolean) {
        stateText = text
        stateConnected = connected
        ui?.onState(text, connected)
        GadgetService.update(text)
    }

    override fun onReady(name: String, captureFormats: String) {
        if (captureFormats.isNotEmpty()) log("board captures: $captureFormats")
        ble.setMicGain(micGain)
        Talk.prewarm()
        if (!ble.console("box.mic $boxMic")) log("this box has no console: mic mode stays at its default")
        sendBoxNs()
        if (boxAec != "default") ble.console("box.afe mode $boxAec")
        main.postDelayed({ fetchClips() }, 800)
    }

    override fun onLog(line: String) = log(line)

    fun log(line: String) {
        logLines.addLast(line)
        while (logLines.size > 40) logLines.removeFirst()
        ui?.onLog(line)
    }
}
