package com.hwgadget.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.ArrayDeque

/**
 * One musegadgets BLE connection (mgcommands.h, Connection flow): scan once to find the board, then remember it
 * and keep it: after a drop the phone waits for it with autoConnect (the board advertises fast for 30 s after a
 * talk press with no phone), so a press reconnects it in well under a second, screen locked or not, as long as the
 * service holds the process. Every GATT operation goes through one queue. Listener callbacks run on the main
 * thread, except onData (the binder thread, in arrival order).
 */
@SuppressLint("MissingPermission")
class GadgetBle(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        fun onState(text: String, connected: Boolean)
        fun onReady(name: String, captureFormats: String)
        fun onGesture(down: Boolean)
        fun onFormat(fmt: AudioFormat)
        fun onData(payload: ByteArray)   // binder thread
        fun onStopMic()
        fun onAudioQueue(payload: ByteArray)
        fun onLog(line: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val prefs = ctx.getSharedPreferences("hwgadget", Context.MODE_PRIVATE)
    private var gatt: BluetoothGatt? = null
    private var control: BluetoothGattCharacteristic? = null
    private var data: BluetoothGattCharacteristic? = null
    private var nusRx: BluetoothGattCharacteristic? = null
    /** Lines the box's console sends back (Nordic UART TX), on the main thread. */
    var onConsoleLine: ((String) -> Unit)? = null
    private val consoleBuf = StringBuilder()
    private val ops = ArrayDeque<() -> Unit>()
    private var busy = false
    private var scanning = false
    private var ready = false
    /** The user wants the board connected: reconnect after every drop until disconnect(). */
    private var wanted = false
    private var featuresSeen = false
    private var captureList = ""
    var connected = false
        private set
    var deviceName = prefs.getString("dev_name", "") ?: ""
        private set
    private var deviceAddr = prefs.getString("dev_addr", null)

    /** LC3 bitrate for push-to-talk turns (capture_bitrate_kbps), sent at every connect. */
    var bitrateKbps = 32
    /** Capture rate (capture_sample_rate): 16000, or 24000 where the box lists it. */
    var captureRate = 16000

    val isWanted get() = wanted
    val isReady get() = ready

    /** Bluetooth off drops the pending autoConnect with it: start over when it's back on. */
    private val adapterCb = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF -> {
                    stopScan()
                    gatt?.close()
                    reset()
                    if (wanted) state("Bluetooth is off: waiting for it", false)
                }
                BluetoothAdapter.STATE_ON -> if (wanted && gatt == null) {
                    log("Bluetooth back on: waiting for the board")
                    connect()
                }
            }
        }
    }

    init {
        ctx.registerReceiver(adapterCb, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    /** Connect to the remembered board (autoConnect: whenever it's in range), or scan for one the first time. */
    fun connect() {
        wanted = true
        if (gatt != null || scanning) return
        if (adapter == null || !adapter.isEnabled) {
            state("Bluetooth is off", false)
            return
        }
        val addr = deviceAddr
        if (addr != null) waitFor(remote(addr)) else scan()
    }

    /** Forget the remembered board and scan for one again. */
    fun rescan() {
        disconnect()
        deviceAddr = null
        prefs.edit().remove("dev_addr").apply()
        connect()
    }

    fun disconnect() {
        wanted = false
        stopScan()
        gatt?.let {
            it.disconnect()
            it.close()
        }
        reset()
        state("Disconnected", false)
    }

    private fun remote(addr: String): BluetoothDevice =
        if (Build.VERSION.SDK_INT >= 34) adapter.getRemoteLeDevice(addr, BluetoothDevice.ADDRESS_TYPE_RANDOM)
        else adapter.getRemoteDevice(addr)

    /** autoConnect: Android connects as soon as the board advertises, with no timeout. */
    private fun waitFor(dev: BluetoothDevice) {
        prepare()
        state("Waiting for ${deviceName.ifEmpty { dev.address }} (press the talk button to wake it)…", false)
        gatt = dev.connectGatt(ctx, true, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun scan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        prepare()
        scanning = true
        state("Scanning for ${Mg.DEBUG_NAME_PREFIX}… (board in debug mode?)", false)
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCb)
        main.postDelayed({
            if (scanning) {
                stopScan()
                wanted = false
                state("No ${Mg.DEBUG_NAME_PREFIX} board found. Is it on and in debug mode?", false)
            }
        }, 15000)
    }

    private fun prepare() {
        featuresSeen = false
        captureList = ""
    }

    private fun reset() {
        gatt = null
        control = null
        data = null
        nusRx = null
        ready = false
        connected = false
        synchronized(ops) {
            ops.clear()
            busy = false
        }
    }

    private fun stopScan() {
        if (scanning) {
            scanning = false
            adapter?.bluetoothLeScanner?.stopScan(scanCb)
        }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            val hasService = result.scanRecord?.serviceUuids?.contains(ParcelUuid(Mg.SERVICE)) == true
            if (!name.startsWith(Mg.DEBUG_NAME_PREFIX) && !hasService) return
            if (!scanning) return
            stopScan()
            deviceName = name
            deviceAddr = result.device.address
            prefs.edit().putString("dev_name", name).putString("dev_addr", deviceAddr).apply()
            state("Connecting to $name (RSSI ${result.rssi})…", false)
            gatt = result.device.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            state("Scan failed ($errorCode)", false)
        }
    }

    // ---- the operation queue ----

    private fun enqueue(op: () -> Unit) {
        synchronized(ops) {
            ops.add(op)
            if (busy) return
            busy = true
        }
        runNext()
    }

    private fun runNext() {
        val op = synchronized(ops) {
            val o = ops.poll()
            if (o == null) busy = false
            o
        } ?: return
        op()
    }

    private fun opDone() = runNext()

    /** A Control write (write without response). */
    fun send(vararg bytes: Int) {
        val c = control ?: return
        val v = ByteArray(bytes.size) { bytes[it].toByte() }
        enqueue {
            val g = gatt
            if (g == null || g.writeCharacteristic(c, v, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) != 0) {
                opDone()
            }
        }
    }

    fun setMicGain(level: Int) = send(Mg.CMD_SET_MIC_GAIN, level.coerceIn(1, 100))

    /** A line to the box's text console (Nordic UART); false if this box has none. */
    fun console(line: String, quiet: Boolean = false): Boolean {
        val c = nusRx ?: return false
        val v = line.toByteArray()
        enqueue {
            val g = gatt
            if (g == null || g.writeCharacteristic(c, v, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) != 0) opDone()
        }
        if (!quiet) log("-> $line")
        return true
    }

    fun applyCaptureFormat() {
        if (!ready) return
        // The rate alone first: a box that doesn't list it refuses just that (invalid_value), not the codec too.
        send(Mg.CMD_SET_SETTINGS, Mg.SET_CAPTURE_RATE, captureRate and 0xff, captureRate shr 8)
        send(Mg.CMD_SET_SETTINGS, Mg.SET_AUDIO_CODEC, Mg.TYPE_LC3,
            Mg.SET_CAPTURE_BITRATE, bitrateKbps and 0xff, bitrateKbps shr 8)
        log("-> codec LC3 ${captureRate / 1000} kHz, $bitrateKbps kb/s")
    }

    /** Ends the turn on the board's face: responding, then done (mgcommands.h, Assistant state). */
    fun endTurn() {
        send(Mg.CMD_ASSISTANT_STATE, Mg.STATE_RESPONDING)
        main.postDelayed({ send(Mg.CMD_ASSISTANT_STATE, Mg.STATE_DONE) }, 300)
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                main.post {
                    connected = true
                    state("Connected, setting up…", true)
                }
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.requestMtu(Mg.MTU)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                main.post {
                    if (gatt !== g) return@post
                    reset()
                    val addr = deviceAddr
                    if (wanted && addr != null) {
                        log("link lost (status $status): waiting for the board")
                        waitFor(remote(addr))
                    } else {
                        state("Disconnected (status $status)", false)
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post { log("MTU $mtu") }
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(Mg.SERVICE)
            if (svc == null) {
                main.post { state("No musegadgets service on this device", true) }
                return
            }
            nusRx = g.getService(Mg.NUS)?.getCharacteristic(Mg.NUS_RX)
            val nusTx = g.getService(Mg.NUS)?.getCharacteristic(Mg.NUS_TX)
            control = svc.getCharacteristic(Mg.CONTROL)
            data = svc.getCharacteristic(Mg.DATA)
            for (c in listOfNotNull(control, data, nusTx)) {
                enqueue {
                    g.setCharacteristicNotification(c, true)
                    val d = c.getDescriptor(Mg.CCCD)
                    if (d == null || g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) != 0) {
                        opDone()
                    }
                }
            }
            send(Mg.CMD_REQUEST_STATUS)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = opDone()

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = opDone()

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == Mg.DATA) {
                listener.onData(value)
                return
            }
            if (c.uuid == Mg.NUS_TX) {
                val text = value.decodeToString()
                main.post {
                    consoleBuf.append(text)
                    while (true) {
                        val k = consoleBuf.indexOf("\n")
                        if (k < 0) break
                        val line = consoleBuf.substring(0, k).trim()
                        consoleBuf.delete(0, k + 1)
                        if (line.isNotEmpty()) onConsoleLine?.invoke(line)
                    }
                    if (consoleBuf.length > 1024) consoleBuf.setLength(0)
                }
                return
            }
            if (value.isEmpty()) return
            main.post { onControl(value) }
        }
    }

    private fun onControl(p: ByteArray) {
        when (p[0].toInt() and 0xff) {
            Mg.CMD_GESTURE -> if (p.size >= 2) {
                when (p[1].toInt() and 0xff) {
                    Mg.GESTURE_DOWN -> { log("<- button down"); listener.onGesture(true) }
                    Mg.GESTURE_UP -> { log("<- button up"); listener.onGesture(false) }
                    else -> log("<- gesture ${p[1].toInt() and 0xff}")
                }
            }
            Mg.CMD_CHANGE_DATA_TYPE -> listener.onFormat(AudioFormat.parse(p))
            Mg.CMD_STOP_MIC -> {
                log("<- stop_mic")
                listener.onStopMic()
            }
            Mg.CMD_AUDIO_QUEUE -> listener.onAudioQueue(p)
            Mg.CMD_SUPPORTED_FEATURES -> {
                if (p.size >= 3 && (p[1].toInt() and 0xff) == Mg.SUB_FEATURE &&
                    (p[2].toInt() and 0xff) == Mg.CMD_CHANGE_DATA_TYPE) {
                    captureList = describeCaptureList(p)
                } else if (p.size >= 2 && (p[1].toInt() and 0xff) != Mg.SUB_FEATURE && !featuresSeen) {
                    featuresSeen = true
                    // request_status answered: the session is ready (its typed lists come right after).
                    main.postDelayed({ onSessionReady() }, 300)
                }
            }
            Mg.CMD_ERROR -> log("<- error " + p.joinToString(" ") { "%02x".format(it) })
            Mg.CMD_LIVE_CALL -> log("<- live_call (ignored: press and hold the talk button instead)")
        }
    }

    private fun onSessionReady() {
        if (ready || gatt == null) return
        ready = true
        // Push-to-talk to this phone; while no phone is connected, presses go to the board's offline queue.
        send(Mg.CMD_SET_SETTINGS, Mg.SET_PUSH_TO_TALK, 1, Mg.SET_AUDIO_QUEUE, 1)
        applyCaptureFormat()
        listener.onReady(deviceName, captureList)
        state("Ready: hold the board's talk button and speak", true)
    }

    /** [supported_features, sub_feature, change_data_type, (codec, count, count x (rate, min kb/s, max kb/s))...] */
    private fun describeCaptureList(p: ByteArray): String {
        val out = StringBuilder()
        var i = 3
        while (i + 2 <= p.size) {
            val codec = p[i].toInt() and 0xff
            val n = p[i + 1].toInt() and 0xff
            i += 2
            repeat(n) {
                if (i + 6 > p.size) return out.toString()
                val rate = Mg.u16(p, i)
                val lo = Mg.u16(p, i + 2)
                val hi = Mg.u16(p, i + 4)
                if (out.isNotEmpty()) out.append(", ")
                out.append("${Mg.typeName(codec)} ${rate / 1000} kHz ").append(if (lo == hi) "$lo" else "$lo–$hi").append(" kb/s")
                i += 6
            }
        }
        return out.toString()
    }

    private fun state(text: String, connected: Boolean) = main.post { listener.onState(text, connected) }

    private fun log(line: String) = main.post { listener.onLog(line) }
}
