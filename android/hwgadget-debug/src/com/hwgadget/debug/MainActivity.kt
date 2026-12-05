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

/**
 * HW-Gadget Debug: connects to the board's BLE debug image (DBG-xxxxxx), records each push-to-talk turn as WAV,
 * shows its waveform, and plays it on the phone's speaker or headphones. The connection and the recordings live in
 * Hub, kept by GadgetService with the screen locked; this screen only watches them.
 */
class MainActivity : Activity(), Hub.Ui {

    private val main = Handler(Looper.getMainLooper())
    private val ble get() = Hub.ble
    private val recordings get() = Hub.recordings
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
    private lateinit var listAdapter: ArrayAdapter<String>
    private var selected: Recording? = null
    private var micGain = 50

    private val prefs by lazy { getSharedPreferences("hwgadget", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hub.init(this)
        player = Player(this)
        micGain = Hub.micGain
        setContentView(buildUi())
        refreshList()
        refreshOutputs()
        (getSystemService(AUDIO_SERVICE) as AudioManager).registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(d: Array<out AudioDeviceInfo>) = refreshOutputs()
            override fun onAudioDevicesRemoved(d: Array<out AudioDeviceInfo>) = refreshOutputs()
        }, main)
        askPermissions()
    }

    override fun onStart() {
        super.onStart()
        Hub.ui = this
        onState(Hub.stateText, Hub.stateConnected)
        logView.text = Hub.logLines.joinToString("\n")
        refreshList()
        if (Hub.capturing) onCaptureStart()
    }

    override fun onStop() {
        if (Hub.ui === this) Hub.ui = null
        super.onStop()
    }

    override fun onDestroy() {
        player.stop()   // the link stays up in GadgetService; its notification's Disconnect ends it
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
            setOnClickListener {
                if (ble.isWanted) GadgetService.stop(this@MainActivity) else GadgetService.start(this@MainActivity)
            }
        }
        val rescanBtn = Button(this).apply {
            text = "Rescan"
            setOnClickListener {
                GadgetService.start(this@MainActivity)
                ble.rescan()
            }
        }
        root.addView(row(connectBtn, rescanBtn))
        root.addView(status)

        root.addView(header("Capture format (board → phone)"))
        bitrateSpin = Spinner(this).apply {
            adapter = spinnerAdapter(bitrates.map { "LC3 16 kHz, $it kb/s" })
            setSelection(bitrates.indexOf(ble.bitrateKbps).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (bitrates[pos] != ble.bitrateKbps) Hub.setBitrate(bitrates[pos])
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
                    Hub.micGain = micGain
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

        root.addView(header("Monitor (hear yourself while you talk)"))
        val mon = Hub.monitor
        val monSwitch = android.widget.Switch(this).apply {
            text = "Play the box's mic to headphones live"
            isChecked = mon.enabled
            setTextColor(Color.WHITE)
            // The theme's "on" colours vanish on this dark page: blue when on, grey when off.
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = android.content.res.ColorStateList(states,
                intArrayOf(Color.rgb(90, 160, 255), Color.rgb(170, 170, 170)))
            trackTintList = android.content.res.ColorStateList(states,
                intArrayOf(Color.rgb(40, 90, 170), Color.rgb(70, 70, 70)))
            setOnCheckedChangeListener { _, on -> mon.enabled = on }
        }
        root.addView(monSwitch)
        monVolLabel = label("")
        val monVol = SeekBar(this).apply {
            max = 200
            progress = mon.volume
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    mon.volume = p
                    showMonVol()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        showMonVol()
        root.addView(monVolLabel)
        root.addView(monVol)
        monOutSpin = Spinner(this).apply {
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val l = outputs.getOrNull(pos)?.label
                    if (l != mon.outputLabel) mon.outputLabel = l
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        root.addView(monOutSpin)
        val measure = Button(this).apply {
            text = "Measure delay"
            setOnClickListener {
                if (!ble.isReady) toast("Connect the box first") else {
                    latencyText.text = "Hold the box's talk button about 7 s, its mic right next to the output above. Stay quiet."
                    Hub.latency.arm(Hub.monitor.outputLabel)
                }
            }
        }
        latencyText = label("Loopback test: plays chirps on the output above, the box hears them; " +
            "run once on Phone speaker and once on the earbuds.", 12f).apply { setTextColor(Color.GRAY) }
        root.addView(measure)
        root.addView(latencyText)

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
        list.isNestedScrollingEnabled = true   // the page scrolls; the list scrolls inside it
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)))

        logView = label("", 11f).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(Color.GRAY)
        }
        root.addView(logView)
        root.setBackgroundColor(Color.rgb(18, 18, 18))
        return android.widget.ScrollView(this).apply {
            setBackgroundColor(Color.rgb(18, 18, 18))
            addView(root)
        }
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

    private lateinit var monVolLabel: TextView
    private lateinit var latencyText: TextView
    private lateinit var monOutSpin: Spinner

    private fun showMonVol() {
        monVolLabel.text = "Monitor volume: ${Hub.monitor.volume} %  (over 100 % boosts)"
    }

    private fun showGain() {
        gainLabel.text = "Mic gain: $micGain  (50 = board's tuned gain)"
    }

    private fun refreshOutputs() {
        val prev = (outputSpin.selectedItemPosition.takeIf { it >= 0 })?.let { outputs.getOrNull(it)?.label }
            ?: prefs.getString("output", null)
        outputs = player.outputs()
        outputSpin.adapter = spinnerAdapter(outputs.map { it.label })
        outputSpin.setSelection(outputs.indexOfFirst { it.label == prev }.coerceAtLeast(0))
        monOutSpin.adapter = spinnerAdapter(outputs.map { it.label })
        monOutSpin.setSelection(outputs.indexOfFirst { it.label == Hub.monitor.outputLabel }.coerceAtLeast(0))
    }

    // ---- recordings ----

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
                        Hub.delete(r)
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

    // ---- live capture (Hub.Ui) ----

    private val levelTick = object : Runnable {
        override fun run() {
            val c = Hub.liveCapture
            if (c != null) {
                level.progress = (c.levelDb + 90).toInt().coerceIn(0, 90)
                liveLabel.text = "Recording… %.1f s  %s  level %.0f dBFS".format(c.seconds, c.fmt, c.levelDb)
            }
            if (Hub.capturing) main.postDelayed(this, 50)
        }
    }

    override fun onCaptureStart() {
        stopPlayback()
        liveLabel.text = "Recording…"
        main.removeCallbacks(levelTick)
        main.post(levelTick)
    }

    override fun onCaptureEnd(text: String) {
        level.progress = 0
        liveLabel.text = text
    }

    override fun onFormatInfo(text: String) {
        formatInfo.text = text
    }

    override fun onRecordings(newest: Recording?) {
        refreshList()
        if (newest != null && !newest.offline) select(newest)
    }

    override fun onState(text: String, connected: Boolean) {
        status.text = text
        connectBtn.text = if (ble.isWanted) "Disconnect" else "Connect"
    }

    override fun onLatency(text: String) {
        latencyText.text = text
        latencyText.setTextColor(Color.WHITE)
    }

    override fun onLog(line: String) {
        logView.text = Hub.logLines.joinToString("\n")
    }

    private fun log(line: String) = Hub.log(line)

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---- permissions ----

    private fun askPermissions() {
        val need = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
        else if (!ble.isWanted) GadgetService.start(this)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        val denied = perms.filterIndexed { i, _ -> results.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
        if (denied.any { it.startsWith("android.permission.BLUETOOTH") }) {
            status.text = "Bluetooth permission is needed to find the board"
        } else if (!ble.isWanted && prefs.getBoolean("auto_start", true)) {
            GadgetService.start(this)   // keep the board's link from the start, screen locked or not
        }
    }
}
