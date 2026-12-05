package com.hwgadget.debug

import android.annotation.SuppressLint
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
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.ArrayDeque

/**
 * One musegadgets BLE connection (mgcommands.h, Connection flow): scan, connect, MTU, subscribe to Control and Data,
 * request_status, then push-to-talk on with the chosen capture format. Every GATT operation goes through one queue
 * (Android runs one at a time). Callbacks reach the listener on the main thread, except onData, which runs on the
 * binder thread in arrival order.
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
        fun onLog(line: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var gatt: BluetoothGatt? = null
    private var control: BluetoothGattCharacteristic? = null
    private var data: BluetoothGattCharacteristic? = null
    private val ops = ArrayDeque<() -> Unit>()
    private var busy = false
    private var scanning = false
    private var ready = false
    var deviceName = ""
        private set

    /** LC3 bitrate for push-to-talk turns (capture_bitrate_kbps), sent at every connect. */
    var bitrateKbps = 32

    val isConnected get() = gatt != null

    fun connect() {
        if (gatt != null || scanning) return
        prepare()
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || !adapter.isEnabled) {
            state("Bluetooth is off", false)
            return
        }
        scanning = true
        state("Scanning for ${Mg.DEBUG_NAME_PREFIX}… (board in debug mode?)", false)
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCb)
        main.postDelayed({
            if (scanning) {
                stopScan()
                state("No ${Mg.DEBUG_NAME_PREFIX} board found. Is it on and in debug mode?", false)
            }
        }, 15000)
    }

    fun disconnect() {
        stopScan()
        gatt?.let {
            it.disconnect()
            it.close()
        }
        reset()
        state("Disconnected", false)
    }

    private fun reset() {
        gatt = null
        control = null
        data = null
        ready = false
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

    fun applyCaptureFormat() {
        if (!ready) return
        send(Mg.CMD_SET_SETTINGS, Mg.SET_AUDIO_CODEC, Mg.TYPE_LC3,
            Mg.SET_CAPTURE_BITRATE, bitrateKbps and 0xff, bitrateKbps shr 8)
        log("-> codec LC3, $bitrateKbps kb/s")
    }

    /** Ends the turn on the board's face: responding, then done (mgcommands.h, Assistant state). */
    fun endTurn() {
        send(Mg.CMD_ASSISTANT_STATE, Mg.STATE_RESPONDING)
        main.postDelayed({ send(Mg.CMD_ASSISTANT_STATE, Mg.STATE_DONE) }, 300)
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                main.post { state("Connected, setting up…", true) }
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.requestMtu(Mg.MTU)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                main.post {
                    if (gatt === g) {
                        reset()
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
            control = svc.getCharacteristic(Mg.CONTROL)
            data = svc.getCharacteristic(Mg.DATA)
            for (c in listOfNotNull(control, data)) {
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
            if (value.isEmpty()) return
            main.post { onControl(value) }
        }
    }

    private var featuresSeen = false
    private var captureList = ""

    private fun onControl(p: ByteArray) {
        val cmd = p[0].toInt() and 0xff
        when (cmd) {
            Mg.CMD_GESTURE -> if (p.size >= 2) {
                when (p[1].toInt() and 0xff) {
                    Mg.GESTURE_DOWN -> { log("<- button down"); listener.onGesture(true) }
                    Mg.GESTURE_UP -> { log("<- button up"); listener.onGesture(false) }
                    else -> log("<- gesture ${p[1].toInt() and 0xff}")
                }
            }
            Mg.CMD_CHANGE_DATA_TYPE -> {
                val fmt = AudioFormat.parse(p)
                listener.onFormat(fmt)
            }
            Mg.CMD_STOP_MIC -> {
                log("<- stop_mic")
                listener.onStopMic()
            }
            Mg.CMD_SUPPORTED_FEATURES -> {
                if (p.size >= 3 && (p[1].toInt() and 0xff) == Mg.SUB_FEATURE &&
                    (p[2].toInt() and 0xff) == Mg.CMD_CHANGE_DATA_TYPE) {
                    captureList = describeCaptureList(p)
                } else if (p.size >= 2 && (p[1].toInt() and 0xff) != Mg.SUB_FEATURE && !featuresSeen) {
                    featuresSeen = true
                    // request_status answered: the session is ready. Push-to-talk on, our capture format.
                    main.postDelayed({ onSessionReady() }, 300)
                }
            }
            Mg.CMD_ERROR -> log("<- error " + p.joinToString(" ") { "%02x".format(it) })
            Mg.CMD_LIVE_CALL -> log("<- live_call (ignored: press and hold the talk button instead)")
        }
    }

    private fun onSessionReady() {
        if (ready) return
        ready = true
        send(Mg.CMD_SET_SETTINGS, Mg.SET_PUSH_TO_TALK, 1)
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

    /** Forget per-connection state before a new connect. */
    fun prepare() {
        featuresSeen = false
        captureList = ""
    }
}
