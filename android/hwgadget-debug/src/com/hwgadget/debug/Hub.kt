package com.hwgadget.debug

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
    /** Loopback delay measurement (Latency.kt); monitoring pauses while it runs. */
    lateinit var latency: Latency
        private set

    fun init(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        prefs = app.getSharedPreferences("hwgadget", Context.MODE_PRIVATE)
        recDir = File(app.filesDir, "recordings")
        ble = GadgetBle(app, this)
        monitor = Monitor(app)
        latency = Latency(app) { text ->
            text.lines().forEach { log(it) }
            ui?.onLatency(text)
        }
        micGain = prefs.getInt("mic_gain", 50)
        ble.bitrateKbps = prefs.getInt("bitrate", 32)
        loadRecordings()
    }

    fun setBitrate(kbps: Int) {
        ble.bitrateKbps = kbps
        prefs.edit().putInt("bitrate", kbps).apply()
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
        val pcm = c.samples()
        if (pcm.isEmpty()) return null
        val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        var f = File(recDir, "${prefix}_$stamp.wav")
        var k = 2
        while (f.exists()) f = File(recDir, "${prefix}_${stamp}_${k++}.wav")
        Wav.write(f, pcm, c.fmt.rate)
        val r = Recording(f, c.fmt.rate, pcm.size, c.fmt.toString(), wall, c.frames, c.peakDb, micGain, offline)
        prefs.edit().putString("meta_" + f.name,
            listOf(r.format, wall, c.frames, c.peakDb, micGain, if (offline) "offline" else "live").joinToString("|"))
            .apply()
        recordings.add(0, r)
        ui?.onRecordings(r)
        return r
    }

    fun delete(r: Recording) {
        r.file.delete()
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
                c.onPcm = { pcm, n -> latency.feed(pcm, n) }
            } else {
                c.onPcm = { pcm, n -> monitor.write(pcm, n) }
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
        main.postDelayed({ fetchClips() }, 800)
    }

    override fun onLog(line: String) = log(line)

    fun log(line: String) {
        logLines.addLast(line)
        while (logLines.size > 8) logLines.removeFirst()
        ui?.onLog(line)
    }
}
