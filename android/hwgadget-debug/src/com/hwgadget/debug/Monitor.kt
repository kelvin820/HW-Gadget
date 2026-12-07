package com.hwgadget.debug

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.media.AudioFormat as AF

/**
 * Live monitoring: each push-to-talk turn's audio, as it's decoded, to the output the user picked (wired or
 * Bluetooth headphones), so they hear their own voice while they talk. A streaming AudioTrack fed without
 * blocking: when the output falls behind, blocks are dropped rather than queued, so the delay can't grow. The
 * track stays open a few seconds after a turn so the next one starts without the output's wake-up delay.
 */
class Monitor(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("hwgadget", Context.MODE_PRIVATE)
    private val player = Player(ctx)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var track: AudioTrack? = null
    private var rate = 0
    private var buf = ShortArray(4096)
    private var written = 0L
    private var dropped = 0
    private var latencySum = 0.0
    private var latencyN = 0
    private var lastProbe = 0L
    private val ts = AudioTimestamp()

    var enabled = prefs.getBoolean("mon_on", false)
        set(v) {
            field = v
            prefs.edit().putBoolean("mon_on", v).apply()
            if (!v) close()
        }

    /** 0..200 %: above 100 % is a software boost (clipped), for a quiet voice or a quiet output. */
    @Volatile var volume = prefs.getInt("mon_vol", 100)
        set(v) {
            field = v
            prefs.edit().putInt("mon_vol", v).apply()
        }

    /** The output's label (Player.outputs); its device is looked up at each turn, as outputs come and go. */
    var outputLabel: String? = prefs.getString("mon_output", null)
        set(v) {
            field = v
            prefs.edit().putString("mon_output", v).apply()
            close()
        }

    fun outputs() = player.outputs()

    private val closer = Runnable { close() }

    /** Whether the open track is a call-link one (see start). */
    private var callTrack = false
    /** The device start was told to play to (a wired headset), or null for the picked output. */
    private var forcedId: Int? = null

    /**
     * A live turn starts at this rate (main thread). call: the turn records from a Bluetooth headset's mic, so the
     * earbuds are on their call link: the monitor plays there too (a voice-call track), not to the chosen output.
     */
    fun start(r: Int, call: Boolean = false, to: android.media.AudioDeviceInfo? = null): String? {
        if (!enabled) return null
        main.removeCallbacks(closer)
        synchronized(lock) {
            if (track != null && rate == r && callTrack == call && forcedId == to?.id) return resetStats()
        }
        close()
        val min = AudioTrack.getMinBufferSize(r, AF.CHANNEL_OUT_MONO, AF.ENCODING_PCM_16BIT)
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(if (call) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AF.Builder().setEncoding(AF.ENCODING_PCM_16BIT).setSampleRate(r)
                    .setChannelMask(AF.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                // Room for ~120 ms: enough to ride out BLE's bursts, small enough to keep the delay down.
                .setBufferSizeInBytes(maxOf(min, r * 2 * 120 / 1000))
                .build()
        } catch (e: Exception) {
            return "monitor: can't open the output (${e.message})"
        }
        // to: the wired headset whose mic the turn records from, so the voice comes back in its own earpieces.
        val dev = to ?: if (call) null else outputs().firstOrNull { it.label == outputLabel }?.device
        if (dev != null) t.preferredDevice = dev
        t.play()
        synchronized(lock) {
            track = t
            rate = r
            callTrack = call
            forcedId = to?.id
        }
        resetStats()
        val routed = t.routedDevice
        return "monitor → " + (outputs().firstOrNull { it.device?.id == routed?.id }?.label
            ?: routed?.productName ?: "system default")
    }

    private fun resetStats(): String? {
        synchronized(lock) {
            dropped = 0
            latencySum = 0.0
            latencyN = 0
        }
        return null
    }

    /** One decoded block (the BLE binder thread): never blocks. */
    fun write(pcm: ShortArray, n: Int) {
        synchronized(lock) {
            val t = track ?: return
            if (buf.size < n) buf = ShortArray(n)
            val g = volume / 100f
            for (i in 0 until n) {
                val v = (pcm[i] * g).toInt()
                buf[i] = v.coerceIn(-32768, 32767).toShort()
            }
            val w = t.write(buf, 0, n, AudioTrack.WRITE_NON_BLOCKING)
            if (w > 0) written += w
            if (w < n) dropped += n - maxOf(w, 0)
            probe(t)
        }
    }

    /** How far behind the output plays what was just written: the phone's share of the delay you hear. */
    private fun probe(t: AudioTrack) {
        val now = System.nanoTime()
        if (now - lastProbe < 200_000_000L) return
        lastProbe = now
        if (!t.getTimestamp(ts)) return
        val played = ts.framePosition + (now - ts.nanoTime) * rate / 1_000_000_000L
        val ms = (written - played) * 1000.0 / rate
        if (ms in 0.0..2000.0) {
            latencySum += ms
            latencyN++
        }
    }

    /** The turn ended: report, and keep the output warm a few seconds for the next one. */
    fun endTurn(): String? {
        if (track == null) return null
        main.removeCallbacks(closer)
        val report = synchronized(lock) {
            val lat = if (latencyN > 0) "~%.0f ms output delay".format(latencySum / latencyN) else "delay unknown"
            "monitor: $lat" + if (dropped > 0) ", ${dropped * 1000 / maxOf(rate, 1)} ms dropped" else ""
        }
        // A call-link track goes now: the earbuds go back to their music link for the reply.
        if (callTrack) close() else main.postDelayed(closer, 5000)
        return report
    }

    fun close() {
        main.removeCallbacks(closer)
        val t = synchronized(lock) {
            val t = track
            track = null
            written = 0
            t
        } ?: return
        try {
            t.pause()
            t.flush()
            t.stop()
        } catch (_: IllegalStateException) {
        }
        t.release()
    }
}
