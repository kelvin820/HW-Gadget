package com.hwgadget.debug

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * A talk turn without the box (hold the button in the chat), 16 kHz mono, from one of two mics:
 *
 * - the phone's own mic: the speech-recognition source (no AGC or noise effects the phone may add elsewhere);
 * - a Bluetooth headset's mic. A2DP carries no mic, so the earbuds switch to their call link while the turn lasts:
 *   HFP (SCO, 16 kHz mSBC or 8 kHz CVSD) or LE Audio. Their music link stops meanwhile, they apply their own call
 *   noise reduction, and the link takes ~0.5-1 s to come up: [ready] says when recording really starts.
 */
class PhoneMic(ctx: Context) {
    private val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val rate = 16000
    @Volatile private var running = false
    private var thread: Thread? = null
    private val out = java.io.ByteArrayOutputStream()
    @Volatile var levelDb = -90.0
        private set
    /** False while the headset's call link comes up; nothing is recorded until then. */
    @Volatile var ready = false
        private set
    /** Why the last start failed in its thread (the headset's link never came up), or null. */
    @Volatile var error: String? = null
        private set
    /** Each block as it's recorded (its thread), e.g. to Live and the monitor. */
    @Volatile var onPcm: ((ShortArray, Int) -> Unit)? = null
    /** The mic of the running (or last) turn: true = the Bluetooth headset. */
    @Volatile var headset = false
        private set

    /**
     * The connected Bluetooth headset's call link for link: "le" (LE Audio), "hfp" (HFP/SCO) or "auto" (LE Audio
     * if the headset offers it, else HFP); null if that link isn't there. A headset with LE Audio turned on usually
     * offers only that one: its HFP shows up once LE Audio is off (on Samsung: Galaxy Wearable).
     */
    fun headsetDevice(link: String = "auto"): AudioDeviceInfo? = am.availableCommunicationDevices.let { all ->
        val le = all.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        val hfp = all.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        when (link) {
            "le" -> le
            "hfp" -> hfp
            else -> le ?: hfp
        }
    }

    /** Every connected headset's call link (LE Audio or HFP), for picking one by name. */
    fun headsets(): List<AudioDeviceInfo> = am.availableCommunicationDevices.filter {
        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    }

    /** Whether the call link is still on dev (a headset can drop it mid-take). */
    fun linkedTo(dev: AudioDeviceInfo) = am.communicationDevice?.id == dev.id

    /** Which call links the connected headset offers: (LE Audio, HFP). */
    fun links(): Pair<Boolean, Boolean> =
        (headsetDevice("le") != null) to (headsetDevice("hfp") != null)

    fun headsetName(link: String = "auto"): String? = headsetDevice(link)?.let { d ->
        val kind = if (d.type == AudioDeviceInfo.TYPE_BLE_HEADSET) "LE Audio" else "HFP"
        val n = d.productName?.toString()?.takeIf { it.isNotBlank() && it != android.os.Build.MODEL }
        if (n != null) "$n（$kind）" else "蓝牙耳机（$kind）"
    }

    /**
     * A wired headset's mic (USB-C headset or adapter, or 3.5 mm): an ordinary input, no call link needed, so it
     * records at once and the monitor can play to its earpieces at media latency. Null if none is plugged in.
     * A USB adapter without a mic shows no input, so it isn't offered.
     */
    fun wiredInput(): AudioDeviceInfo? = am.getDevices(AudioManager.GET_DEVICES_INPUTS).let { ins ->
        ins.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
            ?: ins.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
            ?: ins.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
    }

    /** The wired headset's earpieces (the output side of wiredInput), for the monitor; null if none. */
    fun wiredOutput(): AudioDeviceInfo? {
        val i = wiredInput() ?: return null
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return when (i.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> outs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES }
            else -> outs.firstOrNull { it.type == i.type && it.productName == i.productName }
                ?: outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
        }
    }

    fun wiredName(): String? = wiredInput()?.let { d ->
        val kind = if (d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET) "3.5 mm" else "USB"
        val n = d.productName?.toString()?.takeIf { it.isNotBlank() && it != android.os.Build.MODEL }
        if (n != null) "$n（$kind）" else "有线耳机（$kind）"
    }

    /** What the recording is labelled with (Recording.format). */
    fun formatLabel() = when {
        wired -> "wired mic 16 kHz (" + (if (linkType == AudioDeviceInfo.TYPE_WIRED_HEADSET) "3.5 mm" else "USB") + ")"
        headset -> "headset mic 16 kHz (" + (if (linkType == AudioDeviceInfo.TYPE_BLE_HEADSET) "LE Audio" else "HFP") + ")"
        else -> "phone mic 16 kHz"
    } + (fxInfo?.let { ", $it" } ?: "") + (if (gain != 1f) ", gain %+.0f dB".format(20 * Math.log10(gain.toDouble())) else "")

    private var linkType = 0
    /** This turn's software gain (linear) and whether the phone/wired mic uses the phone's call processing. */
    @Volatile private var gain = 1f
    @Volatile private var callFx = false
    /** The platform effects this turn got (e.g. "AEC+NS+AGC"), or null if none were asked for or offered. */
    @Volatile var fxInfo: String? = null
        private set
    private val fx = mutableListOf<android.media.audiofx.AudioEffect>()
    /** The mic of the running (or last) turn: true = a wired headset's. */
    @Volatile var wired = false
        private set

    /**
     * useHeadset: record from the Bluetooth headset over link (headsetDevice); useWired: from the wired headset
     * (wiredInput). False if the asked-for one isn't there.
     */
    @SuppressLint("MissingPermission")   // the caller asks for RECORD_AUDIO first
    /** device: a particular headset (one of [headsets]) instead of the first one [headsetDevice] finds. */
    fun start(useHeadset: Boolean = false, link: String = "auto", useWired: Boolean = false,
              gainDb: Int = 0, callFx: Boolean = false, device: AudioDeviceInfo? = null): Boolean {
        if (running) return true
        gain = Math.pow(10.0, gainDb / 20.0).toFloat()
        this.callFx = callFx
        fxInfo = null
        val dev = if (useHeadset) device ?: headsetDevice(link) ?: return false else null
        val win = if (useWired) wiredInput() ?: return false else null
        headset = dev != null
        wired = win != null
        linkType = dev?.type ?: win?.type ?: 0
        error = null
        ready = false
        synchronized(out) { out.reset() }
        running = true
        thread = Thread({
            try {
                run(dev, win)
            } catch (e: Exception) {
                error = "麦克风出错：${e.message}"
            } finally {
                release()   // whatever happened, the phone goes back to its normal (music) audio mode
            }
        }, "phone-mic").apply { start() }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun run(dev: AudioDeviceInfo?, wiredIn: AudioDeviceInfo?) {
        if (dev != null) {
            // The call link: the mode first (some phones only start SCO in it), then the device; wait for it.
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (!am.setCommunicationDevice(dev)) return fail("耳机麦克风连不上")
            val t0 = System.nanoTime()
            while (running && am.communicationDevice?.id != dev.id && System.nanoTime() - t0 < 3_000_000_000L)
                Thread.sleep(20)
            if (am.communicationDevice?.id != dev.id) return fail("耳机麦克风 3 秒内没接通")
        }
        if (!running) return release()
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val src = if (dev != null || callFx) MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val rec = try {
            AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate))
        } catch (_: Exception) {
            return fail("麦克风打不开")
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return fail("麦克风打不开")
        }
        if (dev != null) {
            // The headset's input side (the device above is its output side).
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == dev.type }
                ?.let { rec.preferredDevice = it }
        }
        if (wiredIn != null) rec.preferredDevice = wiredIn
        if (callFx && dev == null) attachFx(rec.audioSessionId)
        rec.startRecording()
        ready = true
        val buf = ShortArray(rate / 50)
        val bytes = ByteArray(buf.size * 2)
        val g = gain
        while (running) {
            val n = rec.read(buf, 0, buf.size)
            if (n <= 0) continue
            var e = 0.0
            for (i in 0 until n) {
                if (g != 1f) buf[i] = (buf[i] * g).toInt().coerceIn(-32768, 32767).toShort()
                e += buf[i].toDouble() * buf[i]
                bytes[2 * i] = buf[i].toInt().toByte()
                bytes[2 * i + 1] = (buf[i].toInt() shr 8).toByte()
            }
            levelDb = 10 * Math.log10(e / n / (32768.0 * 32768.0) + 1e-9)
            synchronized(out) { out.write(bytes, 0, n * 2) }
            onPcm?.invoke(buf, n)
        }
        rec.stop()
        for (f in fx) f.release()
        fx.clear()
        rec.release()
        release()
    }

    /**
     * The platform's echo canceller, noise suppressor and AGC on this recording, each where the phone offers it
     * (the voice-call source often brings its own too). fxInfo says which took.
     */
    private fun attachFx(session: Int) {
        val got = mutableListOf<String>()
        fun add(name: String, ok: Boolean, make: () -> android.media.audiofx.AudioEffect?) {
            if (!ok) return
            try {
                make()?.let {
                    it.enabled = true
                    fx.add(it)
                    if (it.enabled) got.add(name)
                }
            } catch (_: Exception) {
            }
        }
        add("AEC", android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
            android.media.audiofx.AcousticEchoCanceler.create(session) }
        add("NS", android.media.audiofx.NoiseSuppressor.isAvailable()) {
            android.media.audiofx.NoiseSuppressor.create(session) }
        add("AGC", android.media.audiofx.AutomaticGainControl.isAvailable()) {
            android.media.audiofx.AutomaticGainControl.create(session) }
        fxInfo = if (got.isEmpty()) "call source" else "call source + " + got.joinToString("+")
    }

    private fun fail(why: String) {
        error = why
        release()
    }

    /** Back to the music link, so the reply plays in stereo over A2DP again. Safe to call more than once. */
    private fun release() {
        if (!headset) return
        try {
            am.clearCommunicationDevice()
        } catch (_: Exception) {
        }
        if (am.mode != AudioManager.MODE_NORMAL) am.mode = AudioManager.MODE_NORMAL
    }

    /** Stops and returns what was recorded. */
    fun stop(): ShortArray {
        running = false
        thread?.join(3500)
        thread = null
        levelDb = -90.0
        ready = false
        val b = synchronized(out) { out.toByteArray() }
        val pcm = ShortArray(b.size / 2)
        java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        return pcm
    }
}
