package com.hwgadget.debug

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone's own text-to-speech engine (TextToSpeech): offline, free, no quota. A TTS provider of its own
 * ("手机内建"), and the fallback when a cloud TTS fails (FallbackTts). Synthesizes to a file, read back as
 * 16-bit mono like the cloud engines' speech. The language follows the text (Chinese characters or not).
 */
object AndroidTts {
    private lateinit var app: Context
    private var tts: TextToSpeech? = null
    private val ready = CountDownLatch(1)
    @Volatile private var ok = false
    private val lock = Any()

    fun init(ctx: Context) {
        if (tts != null) return
        app = ctx.applicationContext
        tts = TextToSpeech(app) { status ->
            ok = status == TextToSpeech.SUCCESS
            ready.countDown()
        }
    }

    val engine = object : TtsEngine {
        override fun speak(text: String, model: String, voice: String): Speech = synth(text)
    }

    val provider = Provider(
        id = "android",
        name = "手机内建",
        asr = null,
        llm = null,
        tts = engine,
        asrModels = emptyList(),
        llmModels = emptyList(),
        ttsModels = listOf("system"),
        voices = listOf("auto"),
        listModels = null,
    )

    private fun synth(text: String): Speech = synchronized(lock) {
        val t = tts ?: throw AiError("手机内建语音没有初始化")
        if (!ready.await(5, TimeUnit.SECONDS) || !ok) throw AiError("手机内建语音引擎无法启动（设置 → 文字转语音）")
        val cjk = text.any { it.code in 0x4E00..0x9FFF }
        val lang = if (cjk) Locale.SIMPLIFIED_CHINESE else Locale.US
        if (t.setLanguage(lang) < TextToSpeech.LANG_AVAILABLE)
            throw AiError("手机内建语音没有 ${lang.displayName} 语音包（设置 → 文字转语音 → 安装语音数据）")
        val f = File(app.cacheDir, "systts.wav")
        f.delete()
        val done = CountDownLatch(1)
        var err: String? = null
        val id = "u" + System.nanoTime()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == id) done.countDown() }
            @Deprecated("old callback")
            override fun onError(utteranceId: String?) { if (utteranceId == id) { err = "error"; done.countDown() } }
            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId == id) { err = "error $errorCode"; done.countDown() }
            }
        })
        if (t.synthesizeToFile(text, null, f, id) != TextToSpeech.SUCCESS) throw AiError("手机内建语音：合成请求被拒")
        if (!done.await(30, TimeUnit.SECONDS)) throw AiError("手机内建语音：合成超时")
        err?.let { throw AiError("手机内建语音：$it") }
        return readWav(f.readBytes())
    }

    /** A WAV as the engine wrote it: any chunks before "data", mono or stereo (left kept), 16-bit. */
    fun readWav(b: ByteArray): Speech {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        if (b.size < 12 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") throw AiError("手机内建语音：不是 WAV")
        var rate = 22050
        var ch = 1
        var bits = 16
        var i = 12
        while (i + 8 <= b.size) {
            val id = String(b, i, 4)
            var len = bb.getInt(i + 4)
            if (len < 0 || i + 8 + len > b.size) len = b.size - i - 8   // a streamed WAV leaves the size unset
            if (id == "fmt ") {
                ch = bb.getShort(i + 10).toInt()
                rate = bb.getInt(i + 12)
                bits = bb.getShort(i + 22).toInt()
            } else if (id == "data") {
                if (bits != 16) throw AiError("手机内建语音：$bits-bit WAV")
                val n = len / 2 / ch
                val out = ShortArray(n) { k -> bb.getShort(i + 8 + k * 2 * ch) }
                return Speech(out, rate)
            }
            i += 8 + len + (len and 1)
        }
        throw AiError("手机内建语音：WAV 没有声音资料")
    }
}

/**
 * A cloud TTS with the phone's own as the fallback: a failed piece (quota, network, a refused model) is spoken by
 * AndroidTts instead, and `reason` says why (the turn shows it). After a quota error the cloud one rests a minute.
 */
class FallbackTts(private val primary: TtsEngine) : TtsEngine {
    @Volatile var reason: String? = null
        private set

    override fun speak(text: String, model: String, voice: String): Speech {
        if (resting()) return fallback(text, null)
        return try {
            primary.speak(text, model, voice)
        } catch (e: AiError) {
            fallback(text, e)
        }
    }

    override fun speakStream(text: String, model: String, voice: String, onPcm: (ShortArray, Int) -> Unit) {
        if (resting()) {
            fallback(text, null).let { onPcm(it.pcm, it.rate) }
            return
        }
        var sent = false
        try {
            primary.speakStream(text, model, voice) { pcm, r -> sent = true; onPcm(pcm, r) }
        } catch (e: AiError) {
            if (sent) throw e   // part of it already played: don't say it twice
            fallback(text, e).let { onPcm(it.pcm, it.rate) }
        }
    }

    private fun fallback(text: String, e: AiError?): Speech {
        if (e != null) {
            reason = e.message?.substringBefore("（")?.take(80)
            if (e.message?.contains(" 429") == true) {
                // The cloud one rests as the 429 says (1 min if it doesn't), at most 5 min: a quota fixed meanwhile
                // (billing turned on) is used again soon, and refusals don't eat requests.
                val ms = (Gemini.retryMs(e.message) ?: 60_000L).coerceIn(10_000L, 5 * 60_000L)
                restUntil = System.nanoTime() + ms * 1_000_000L
            }
        } else if (reason == null) {
            reason = "云端语音配额用完，暂用手机内建"
        }
        return AndroidTts.engine.speak(text, "system", "auto")
    }

    companion object {
        @Volatile private var restUntil = 0L
        private fun resting() = System.nanoTime() < restUntil
    }
}
