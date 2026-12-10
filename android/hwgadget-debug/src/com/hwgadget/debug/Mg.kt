package com.hwgadget.debug

import java.util.UUID

/** musegadgets protocol constants (../../protocols/mgcommands.h). */
object Mg {
    val SERVICE: UUID = UUID.fromString("65E6635D-174A-4AF0-805E-D1EDED7C2A63")
    val CONTROL: UUID = UUID.fromString("732CE4AB-9F36-4F11-9147-0BAC4FCE97C4")
    val DATA: UUID = UUID.fromString("5B84AFDF-3B31-4FEF-89E6-514A4A97ABB3")
    /** Nordic UART: the box's text console (the debug image's "box.<module> <value>" audio controls). */
    val NUS: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    val NUS_RX: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
    val NUS_TX: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    /** Device Information: the model number ("Waveshare ESP32-S3-Touch-AMOLED-1.43C"). */
    val DIS: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val DIS_MODEL: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")

    /** The BLE debug image advertises as DBG-<tail> (esp32/main/ble_server.c). */
    const val DEBUG_NAME_PREFIX = "DBG-"
    const val MTU = 247

    const val CMD_START_MIC = 1
    const val CMD_STOP_MIC = 2
    const val CMD_CHANGE_DATA_TYPE = 8
    const val CMD_SET_MIC_GAIN = 9
    const val CMD_REQUEST_STATUS = 10
    const val CMD_GESTURE = 11
    const val CMD_SUPPORTED_FEATURES = 16
    const val CMD_STREAM_AUDIO = 29
    // stream_audio sub-commands (mgcommands.h, Audio playback)
    const val SA_REQUEST_CAPS = 0
    const val SA_REPORT_CAPS = 1
    const val SA_START = 2
    const val SA_STOP = 3
    const val SA_REQUEST_BUFFER_UPDATE = 4
    const val SA_BUFFER_UPDATE = 5
    const val SA_FLUSH = 6
    const val SA_KEEP = 0
    const val SA_DROP = 1
    const val CMD_ERROR = 25
    const val CMD_GET_SETTINGS = 63
    const val CMD_AUDIO_QUEUE = 76
    const val CMD_SET_SETTINGS = 65
    const val CMD_ASSISTANT_STATE = 0x83
    const val CMD_LIVE_CALL = 0x85
    const val SUB_FEATURE = 0xFE

    const val TYPE_SBC = 1
    const val TYPE_PCM = 6
    const val TYPE_LC3 = 19
    const val TYPE_AUDIO_QUEUE = 23

    const val AQ_STATUS = 1
    const val AQ_CLEAR = 3
    const val AQ_CLIP_INFO = 4
    const val AQ_READ_CLIP = 5

    const val SET_PUSH_TO_TALK = 2
    const val SET_AUDIO_CODEC = 7
    const val SET_AUDIO_QUEUE = 8
    const val SET_SPEAKER_VOLUME = 10
    const val SET_CAPTURE_RATE = 13
    const val SET_CAPTURE_BITRATE = 14

    const val GESTURE_DOWN = 0
    const val GESTURE_UP = 1

    const val STATE_RESPONDING = 3
    const val STATE_DONE = 4

    const val LC3_DEFAULT_FRAME_US = 10000
    const val LC3_DEFAULT_FRAME_BYTES = 40

    fun charName(u: UUID) = when (u) {
        CONTROL -> "control"
        DATA -> "data"
        NUS_RX -> "console rx"
        NUS_TX -> "console tx"
        DIS_MODEL -> "model"
        else -> u.toString().take(8)
    }

    fun typeName(t: Int) = when (t) {
        TYPE_SBC -> "SBC"
        TYPE_PCM -> "PCM"
        TYPE_LC3 -> "LC3"
        else -> "type $t"
    }

    fun u32(b: ByteArray, i: Int): Long = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)
    fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
}

/** [change_data_type, type, rate u16, channels, frame bytes u16, frame us u16], the format optional. */
data class AudioFormat(val type: Int, val rate: Int, val channels: Int, val frameBytes: Int, val frameUs: Int) {
    val kbps: Int get() = if (frameUs > 0) frameBytes * 8000 / frameUs else 0

    override fun toString() = "${Mg.typeName(type)} ${rate / 1000.0} kHz" +
        (if (type == Mg.TYPE_LC3) " ${kbps} kb/s" else "")

    companion object {
        fun parse(p: ByteArray): AudioFormat {
            val type = p[1].toInt() and 0xff
            val rate = if (p.size >= 4) Mg.u16(p, 2) else 16000
            val ch = if (p.size >= 5) p[4].toInt() and 0xff else 1
            var fb = if (p.size >= 7) Mg.u16(p, 5) else 0
            var fus = if (p.size >= 9) Mg.u16(p, 7) else 0
            if (type == Mg.TYPE_LC3) {
                if (fb == 0) fb = Mg.LC3_DEFAULT_FRAME_BYTES
                if (fus == 0) fus = Mg.LC3_DEFAULT_FRAME_US
            }
            return AudioFormat(type, rate, ch, fb, fus)
        }
    }
}
