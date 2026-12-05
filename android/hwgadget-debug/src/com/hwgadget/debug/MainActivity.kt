package com.hwgadget.debug

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * HW-Gadget Debug: connects to the board's BLE debug image (DBG-xxxxxx), records each push-to-talk turn as WAV,
 * shows its waveform, and plays it on the phone's speaker or headphones.
 */
class MainActivity : Activity(), GadgetBle.Listener {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var ble: GadgetBle
    private lateinit var player: Player

    private lateinit var status: TextView
    private lateinit var connectBtn: Button
    private lateinit var formatInfo: TextView
    private lateinit var bitrateSpin: Spinner
    private lateinit var gainLabel: TextView
    private lateinit var gainBar: SeekBar
    private lateinit var level: ProgressBar
    private lateinit var liveLabel: TextView
    private lateinit var outputSpin: Spinner
    private lateinit var wave: WaveView
    private lateinit var selLabel: TextView
    private lateinit var list: ListView
    private lateinit var logView: TextView

    private val bitrates = listOf(32, 48, 64, 96)
    private var outputs = listOf<Player.Output>()
    private val recordings = mutableListOf<Recording>()
    private lateinit var listAdapter: ArrayAdapter<String>
    private var selected: Recording? = null
    private val logLines = ArrayDeque<String>()

    @Volatile private var capture: Capture? = null
    private var capturing = false
    private var micGain = 50

    private val recDir by lazy { File(filesDir, "recordings") }
    private val prefs by lazy { getSharedPreferences("hwgadget", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble = GadgetBle(this, this)
        player = Player(this)
        micGain = prefs.getInt("mic_gain", 50)
        ble.bitrateKbps = prefs.getInt("bitrate", 32)
        setContentView(buildUi())
        loadRecordings()
        refreshOutputs()
        (getSystemService(AUDIO_SERVICE) as AudioManager).registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(d: Array<out AudioDeviceInfo>) = refreshOutputs()
            override fun onAudioDevicesRemoved(d: Array<out AudioDeviceInfo>) = refreshOutputs()
        }, main)
        askPermissions()
    }

    override fun onDestroy() {
        player.stop()
        ble.disconnect()
        super.onDestroy()
    }

    // ---- UI ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for (v in views) addView(v)
    }

    private fun label(text: String, size: Float = 14f, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun header(text: String) = label(text, 13f, true).apply {
        setTextColor(Color.rgb(140, 190, 255))
        setPadding(0, dp(12), 0, dp(4))
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or
                android.view.WindowInsets.Type.displayCutout())
            v.setPadding(dp(16) + bars.left, dp(12) + bars.top, dp(16) + bars.right, dp(8) + bars.bottom)
            insets
        }
        root.addView(label("HW-Gadget Debug", 20f, true))
        status = label("Not connected", 14f)
        connectBtn = Button(this).apply {
            text = "Connect"
            setOnClickListener { if (ble.isConnected) ble.disconnect() else ble.connect() }
        }
        root.addView(row(connectBtn, status.apply { setPadding(dp(8), 0, 0, 0) }))

        root.addView(header("Capture format (board → phone)"))
        bitrateSpin = Spinner(this).apply {
            adapter = spinnerAdapter(bitrates.map { "LC3 16 kHz, $it kb/s" })
            setSelection(bitrates.indexOf(ble.bitrateKbps).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (bitrates[pos] == ble.bitrateKbps) return
                    ble.bitrateKbps = bitrates[pos]
                    prefs.edit().putInt("bitrate", ble.bitrateKbps).apply()
                    ble.applyCaptureFormat()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        root.addView(bitrateSpin)
        formatInfo = label("", 12f).apply { setTextColor(Color.GRAY) }
        root.addView(formatInfo)

        gainLabel = label("")
        gainBar = SeekBar(this).apply {
            max = 99
            progress = micGain - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    micGain = p + 1
                    showGain()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {
                    prefs.edit().putInt("mic_gain", micGain).apply()
                    if (ble.isConnected) ble.setMicGain(micGain)
                }
            })
        }
        showGain()
        root.addView(gainLabel)
        root.addView(gainBar)

        root.addView(header("Live"))
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 90 }
        liveLabel = label("Idle")
        root.addView(level, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)))
        root.addView(liveLabel)

        root.addView(header("Playback"))
        outputSpin = Spinner(this)
        root.addView(outputSpin)
        wave = WaveView(this)
        root.addView(wave, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)))
        selLabel = label("No recording selected", 12f).apply { setTextColor(Color.GRAY) }
        root.addView(selLabel)
        val play = Button(this).apply { text = "Play"; setOnClickListener { playSelected() } }
        val stop = Button(this).apply { text = "Stop"; setOnClickListener { stopPlayback() } }
        val export = Button(this).apply { text = "Export WAV"; setOnClickListener { selected?.let { exportWav(it) } } }
        root.addView(row(play, stop, export))

        root.addView(header("Recordings (tap: select, long-press: more)"))
        listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        list = ListView(this).apply {
            adapter = listAdapter
            setOnItemClickListener { _, _, pos, _ -> select(recordings[pos]) }
            setOnItemLongClickListener { _, _, pos, _ ->
                recordingMenu(recordings[pos])
                true
            }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        logView = label("", 11f).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(Color.GRAY)
        }
        root.addView(logView)
        root.setBackgroundColor(Color.rgb(18, 18, 18))
        return root
    }

    /** A spinner adapter whose text shows on the dark theme, closed and open. */
    private fun spinnerAdapter(items: List<String>) =
        object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(pos: Int, convert: View?, parent: ViewGroup): View =
                (super.getView(pos, convert, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                }

            override fun getDropDownView(pos: Int, convert: View?, parent: ViewGroup): View =
                (super.getDropDownView(pos, convert, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.rgb(40, 40, 40))
                    textSize = 16f
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                }
        }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    private fun showGain() {
        gainLabel.text = "Mic gain: $micGain  (50 = board's tuned gain)"
    }

    private fun refreshOutputs() {
        val prev = (outputSpin.selectedItemPosition.takeIf { it >= 0 })?.let { outputs.getOrNull(it)?.label }
            ?: prefs.getString("output", null)
        outputs = player.outputs()
        outputSpin.adapter = spinnerAdapter(outputs.map { it.label })
        outputSpin.setSelection(outputs.indexOfFirst { it.label == prev }.coerceAtLeast(0))
    }

    // ---- recordings ----

    private fun loadRecordings() {
        recordings.clear()
        recDir.listFiles { f -> f.name.endsWith(".wav") }?.sortedByDescending { it.name }?.forEach { f ->
            val meta = prefs.getString("meta_" + f.name, null)?.split("|")
            val rate = Wav.rate(f)
            val samples = ((f.length() - 44) / 2).toInt()
            recordings.add(Recording(f, rate, samples, meta?.getOrNull(0) ?: "?",
                meta?.getOrNull(1)?.toDoubleOrNull() ?: 0.0, meta?.getOrNull(2)?.toIntOrNull() ?: 0,
                meta?.getOrNull(3)?.toDoubleOrNull() ?: 0.0, meta?.getOrNull(4)?.toIntOrNull() ?: 0))
        }
        refreshList()
    }

    private fun refreshList() {
        listAdapter.clear()
        listAdapter.addAll(recordings.map { it.label() })
    }

    private fun select(r: Recording) {
        selected = r
        wave.setSamples(r.pcm())
        selLabel.text = r.label()
    }

    private fun recordingMenu(r: Recording) {
        AlertDialog.Builder(this).setTitle(r.file.name)
            .setItems(arrayOf("Play", "Export WAV to Downloads", "Delete")) { _, which ->
                when (which) {
                    0 -> { select(r); playSelected() }
                    1 -> exportWav(r)
                    2 -> {
                        r.file.delete()
                        prefs.edit().remove("meta_" + r.file.name).apply()
                        recordings.remove(r)
                        if (selected == r) {
                            selected = null
                            wave.setSamples(ShortArray(0))
                            selLabel.text = "No recording selected"
                        }
                        refreshList()
                    }
                }
            }.show()
    }

    private fun playSelected() {
        val r = selected ?: recordings.firstOrNull()?.also { select(it) } ?: return
        val out = outputs.getOrNull(outputSpin.selectedItemPosition)
        prefs.edit().putString("output", out?.label).apply()
        val pcm = r.pcm()
        val t = player.play(pcm, r.rate, out?.device) ?: return
        val total = pcm.size
        val tick = object : Runnable {
            override fun run() {
                val pos = try { t.playbackHeadPosition } catch (_: Exception) { total }
                if (pos >= total || t.playState != android.media.AudioTrack.PLAYSTATE_PLAYING) {
                    wave.cursor = -1f
                    return
                }
                wave.cursor = pos.toFloat() / total
                main.postDelayed(this, 30)
            }
        }
        main.post(tick)
        val routed = t.routedDevice
        if (out?.device != null && routed != null && routed.id != out.device.id) {
            log("played on ${routed.productName} (the system kept its own route)")
        }
    }

    private fun stopPlayback() {
        player.stop()
        wave.cursor = -1f
    }

    private fun exportWav(r: Recording) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, r.file.name)
            put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/HW-Gadget")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            toast("Export failed")
            return
        }
        contentResolver.openOutputStream(uri)?.use { out -> r.file.inputStream().use { it.copyTo(out) } }
        toast("Saved to Download/HW-Gadget/${r.file.name}")
    }

    // ---- live capture ----

    private val levelTick = object : Runnable {
        override fun run() {
            val c = capture
            if (c != null) {
                level.progress = (c.levelDb + 90).toInt().coerceIn(0, 90)
                liveLabel.text = "Recording… %.1f s  %s  level %.0f dBFS".format(c.seconds, c.fmt, c.levelDb)
            }
            if (capturing) main.postDelayed(this, 50)
        }
    }

    override fun onGesture(down: Boolean) {
        if (down) {
            capturing = true
            capture = null   // its change_data_type comes next
            stopPlayback()
            liveLabel.text = "Recording…"
            main.post(levelTick)
        }
    }

    override fun onFormat(fmt: AudioFormat) {
        formatInfo.text = "Board sends: $fmt (${fmt.frameBytes} B frames)"
        if (capturing) {
            capture = Capture(fmt)
            if (!capture!!.decodable) log("can't decode $fmt in this app yet: set LC3 16 kHz")
        }
    }

    override fun onData(payload: ByteArray) {
        capture?.feed(payload)   // binder thread; Data before button_down has no capture and is dropped
    }

    override fun onStopMic() {
        val c = capture
        capturing = false
        capture = null
        level.progress = 0
        ble.endTurn()
        if (c == null) {
            liveLabel.text = "Idle (no audio came)"
            return
        }
        val wall = (System.nanoTime() - c.t0) / 1e9
        val pcm = c.samples()
        if (pcm.isEmpty()) {
            liveLabel.text = "Idle (${c.bytes} B received, nothing decoded)"
            return
        }
        val name = "ptt_" + SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date()) + ".wav"
        val f = File(recDir, name)
        Wav.write(f, pcm, c.fmt.rate)
        val r = Recording(f, c.fmt.rate, pcm.size, c.fmt.toString(), wall, c.frames, c.peakDb, micGain)
        prefs.edit().putString("meta_$name", listOf(r.format, wall, c.frames, c.peakDb, micGain).joinToString("|"))
            .apply()
        recordings.add(0, r)
        refreshList()
        select(r)
        liveLabel.text = "Saved %.2f s, %d frames%s".format(r.seconds, c.frames,
            if (c.badNotifications > 0) ", ${c.badNotifications} bad notifications" else "")
        log("utterance: %.2f s audio in %.2f s wall, %d frames, %d B".format(r.seconds, wall, c.frames, c.bytes))
    }

    override fun onState(text: String, connected: Boolean) {
        status.text = text
        connectBtn.text = if (connected) "Disconnect" else "Connect"
    }

    override fun onReady(name: String, captureFormats: String) {
        if (captureFormats.isNotEmpty()) log("board captures: $captureFormats")
        ble.setMicGain(micGain)
    }

    override fun onLog(line: String) = log(line)

    private fun log(line: String) {
        logLines.addLast(line)
        while (logLines.size > 6) logLines.removeFirst()
        logView.text = logLines.joinToString("\n")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---- permissions ----

    private fun askPermissions() {
        val need = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (results.any { it != PackageManager.PERMISSION_GRANTED }) {
            status.text = "Bluetooth permission is needed to find the board"
        }
    }
}
