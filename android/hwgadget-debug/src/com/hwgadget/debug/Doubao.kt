package com.hwgadget.debug

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** What Talk drives in Live mode: Gemini Live (LiveSession) or Doubao's realtime model (DuplexSession). */
interface LiveLink {
    val open: Boolean
    fun connect()
    /** The user starts talking (the button went down). */
    fun activityStart()
    /** Mic audio, any thread: 16-bit mono at rate. */
    fun audio(pcm: ShortArray, n: Int, rate: Int)
    /** The user stopped (the button came up): the model answers now. */
    fun activityEnd()
    fun close()
}

/**
 * Doubao's realtime speech model 3.0 (Seeduplex, model 1.2.6.1) over its WebSocket: JSON text frames in the
 * OpenAI-Realtime style (session.create, input_audio_buffer.append, ...), 16 kHz PCM in, 24 kHz PCM out, both
 * sides transcribed. The model is full duplex and listens all the time; here the talk button marks the turns: the
 * mic is "muted" between presses (input_audio_mute.commit). Its own voice detection still decides where speech
 * starts and ends, so each press is padded with silence: 0.3 s before, and after the release until the transcript
 * comes (about 1 s).
 * Its ASR runs two-pass (re-recognizes each finished utterance): on whispered speech that halved the errors.
 *
 * Audio must come at real-time pace (it drops or rejects audio sent faster). Callbacks come on OkHttp's thread.
 * The key (one API key from the Doubao Voice console) goes in a header, never the URL or a log.
 */
class DuplexSession(
    private val key: String,
    private val system: String,
    voice: String,
    private val listener: LiveSession.Listener,
    /** Words to expect (its ASR context). */
    private val hotwords: List<String> = emptyList(),
) : LiveLink {
    private val voice = Doubao.voiceOr(voice)

    @Volatile override var open = true
        private set
    @Volatile private var ready = false
    private val pending = ArrayList<String>()
    private var ws: WebSocket? = null
    private val buf = java.io.ByteArrayOutputStream()
    private var rs: Resampler? = null
    /** The user's text for the current utterance (its deltas are the whole text so far, not pieces). */
    private var heard = ""
    /** An answer is being spoken (output_audio.started .. done). */
    @Volatile private var answering = false

    override fun connect() {
        ws = client.newWebSocket(Request.Builder().url(Doubao.URL).header("X-Api-Key", key).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(Doubao.sessionCreate(system, voice, hotwords).toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    closed(if (code == 1000) null else "豆包实时: closed $code ${reason.take(160)}")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val body = try { response?.body?.string() } catch (_: Exception) { null }
                    closed("豆包实时: ${response?.code?.let { "$it " } ?: ""}${t.message ?: t.javaClass.simpleName}" +
                        (body?.takeIf { it.isNotBlank() }?.let { " · ${it.take(160)}" } ?: "") +
                        Doubao.hint(response?.code))
                }
            })
    }

    private fun handle(text: String) {
        val e = try { JSONObject(text) } catch (_: Exception) { return }
        when (e.optString("type")) {
            "session.created" -> {
                // Muted until the first press: the model listens to the uplink all the time otherwise.
                ws?.send(JSONObject().put("type", "input_audio_mute.commit").toString())
                val queued = synchronized(pending) {
                    ready = true
                    pending.toList().also { pending.clear() }
                }
                for (q in queued) ws?.send(q)
            }
            "conversation.item.input_audio_transcription.started" -> heard = ""
            "conversation.item.input_audio_transcription.delta" -> {
                val d = e.optString("delta")
                if (d.startsWith(heard)) {   // the whole text so far: pass on the new end
                    if (d.length > heard.length) listener.onInputText(d.substring(heard.length))
                    heard = d
                }
            }
            "conversation.item.input_audio_transcription.completed" -> {
                // Two-pass: the final text may differ from the deltas. Sent as a correction marker plus the text.
                val t = e.optString("text")
                if (t != heard) listener.onInputText(REPLACE + t)
                heard = ""
                done = true
            }
            "response.output_audio.started" -> answering = true
            "response.output_text.delta" -> e.optString("delta").takeIf { it.isNotEmpty() }?.let(listener::onOutputText)
            "response.output_audio.delta" -> {
                val b = Base64.decode(e.optString("delta"), Base64.DEFAULT)
                val pcm = ShortArray(b.size / 2)
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                if (pcm.isNotEmpty()) listener.onAudio(pcm, 24000)
            }
            "response.output_audio.done" -> {   // response.done comes only with the next event: this ends the turn
                answering = false
                listener.onTurnComplete()
            }
            "response.canceled" -> answering = false
            "error" -> {
                val err = e.optJSONObject("error")
                val msg = err?.optString("message")?.takeIf { it.isNotEmpty() } ?: e.toString().take(200)
                close()
                closed("豆包实时: ${err?.optString("code") ?: ""} ${msg.take(200)}")
            }
            "session.closed" -> close()
        }
    }

    private fun send(msg: JSONObject) {
        val s = msg.toString()
        synchronized(pending) {
            if (!ready) {
                pending.add(s)
                return
            }
        }
        ws?.send(s)
    }

    override fun activityStart() {
        tail?.interrupt()
        tail = null
        if (answering) send(JSONObject().put("type", "response.cancel"))   // talked over
        synchronized(buf) { buf.reset() }
        send(JSONObject().put("type", "input_audio_unmute.commit"))
        // Its voice detection misses speech that starts with the very first sample (a box take begins at the
        // press): 0.3 s of silence first. Measured on the PC: without it, takes went unheard.
        repeat(LEAD_CHUNKS) { send(silence) }
    }

    override fun audio(pcm: ShortArray, n: Int, rate: Int) {
        val msgs = ArrayList<JSONObject>()
        synchronized(buf) {
            val r = rs?.takeIf { it.from == rate } ?: Resampler(rate, 16000).also { rs = it }
            for (s in r.push(pcm, n)) {
                buf.write(s.toInt() and 0xff)
                buf.write(s.toInt() shr 8 and 0xff)
                if (buf.size() >= CHUNK) msgs.add(flushLocked()!!)
            }
        }
        for (m in msgs) send(m)
    }

    private fun flushLocked(): JSONObject? {
        if (buf.size() == 0) return null
        val data = Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP)
        buf.reset()
        return JSONObject().put("type", "input_audio_buffer.append").put("audio", data)
    }

    /**
     * The button came up. input_audio_buffer.commit doesn't end the utterance (measured: no transcript follows);
     * only about 1 s of silence does. So silence goes on at real-time pace until the utterance's transcript is in
     * (or TAIL_MS), then the mic is muted.
     */
    override fun activityEnd() {
        synchronized(buf) { flushLocked() }?.let { send(it) }
        done = false
        tail = Thread {
            val t0 = System.nanoTime()
            var k = 0
            try {
                while (!done && (System.nanoTime() - t0) / 1_000_000 < TAIL_MS) {
                    send(silence)
                    k++
                    val wait = (t0 + k * 20_000_000L - System.nanoTime()) / 1_000_000
                    if (wait > 0) Thread.sleep(wait)
                }
                send(JSONObject().put("type", "input_audio_mute.commit"))
            } catch (_: InterruptedException) {   // the next press: it unmutes anyway
            }
        }.also { it.start() }
    }

    @Volatile private var tail: Thread? = null
    /** The utterance's transcript came: the trailing silence can stop. */
    @Volatile private var done = false
    private val silence = JSONObject().put("type", "input_audio_buffer.append")
        .put("audio", Base64.encodeToString(ByteArray(CHUNK), Base64.NO_WRAP))

    override fun close() {
        try {
            ws?.send(JSONObject().put("type", "session.close").toString())
        } catch (_: Exception) {
        }
        ws?.close(1000, null)
        closed(null)
    }

    private fun closed(why: String?) {
        if (!open) return
        open = false
        listener.onClosed(why)
    }

    companion object {
        /** 20 ms at 16 kHz, 16-bit: the packet size the service asks for. */
        private const val CHUNK = 640
        /** 0.3 s of silence before each press's audio. */
        const val LEAD_CHUNKS = 15
        /** The most trailing silence after a release (it ends the utterance after about 1 s of it). */
        const val TAIL_MS = 3000L
        /** onInputText(REPLACE + text): the whole heard text is now text (the second pass corrected it). */
        const val REPLACE = "\u0000"
        private val client by lazy {
            OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
        }
    }
}

/** Streaming sample-rate converter: a windowed-sinc low-pass (so 24 -> 16 kHz doesn't alias) and linear phase. */
class Resampler(val from: Int, private val to: Int) {
    private val taps = 24
    private val cut = 0.45 * minOf(from, to) / from   // cycles per input sample
    private var pos = 0.0          // the next output's position, in input samples from the newest history start
    private val all = ArrayList<Double>()

    fun push(x: ShortArray, n: Int): ShortArray {
        if (from == to) return x.copyOf(n)
        for (i in 0 until n) all.add(x[i].toDouble())
        val out = ArrayList<Short>()
        val step = from.toDouble() / to
        while (pos + taps < all.size) {
            val c = pos.toInt()
            val f = pos - c
            var acc = 0.0
            var wsum = 0.0
            for (k in -taps + 1..taps) {
                val idx = c + k
                if (idx < 0) continue
                val t = k - f
                val w = 0.5 + 0.5 * cos(PI * t / taps)
                val s = if (t == 0.0) 2 * cut else sin(2 * PI * cut * t) / (PI * t)
                acc += all[idx] * s * w
                wsum += s * w
            }
            out.add((acc / wsum).coerceIn(-32768.0, 32767.0).toInt().toShort())
            pos += step
        }
        val drop = (pos.toInt() - taps).coerceAtLeast(0)   // keep only the history still needed
        if (drop > 0) {
            all.subList(0, drop).clear()
            pos -= drop
        }
        return out.toShortArray()
    }
}

/**
 * Doubao (ByteDance, Volcengine): the one realtime model's key (Seeduplex) gives speech recognition, speech
 * synthesis and the Live mode. Its chat model (doubao-seed-*) is on Volcano Ark with a key of its own: not here yet.
 */
object Doubao {
    const val URL = "wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue"
    const val MODEL = "1.2.6.1"
    val voices = listOf("zh_female_vv_jupiter_bigtts", "zh_female_xiaohe_jupiter_bigtts",
        "zh_male_yunzhou_jupiter_bigtts", "zh_male_xiaotian_jupiter_bigtts")

    fun voiceOr(v: String) = if (v in voices || v.startsWith("zh_") || v.startsWith("en_") ||
        v.startsWith("ICL_") || v.startsWith("saturn_")) v else voices[0]

    fun sessionCreate(system: String, voice: String, hotwords: List<String> = emptyList()): JSONObject {
        val extra = JSONObject().put("enable_asr_twopass", true)
        if (hotwords.isNotEmpty()) extra.put("context", JSONObject().put("hotwords",
            JSONArray().apply { hotwords.forEach { put(JSONObject().put("word", it)) } }))
        return JSONObject().put("type", "session.create").put("session", JSONObject()
            .put("model", MODEL)
            .put("instructions", system)
            .put("audio", JSONObject()
                .put("input", JSONObject().put("format", JSONObject().put("type", "pcm").put("rate", 16000)))
                .put("output", JSONObject().put("format", JSONObject().put("type", "pcm_s16le").put("rate", 24000))
                    .put("voice", voiceOr(voice)))))
            .put("extension", JSONObject().put("asr", JSONObject().put("extra", extra))
                .put("tts", JSONObject()).put("dialog", JSONObject()))
    }

    fun hint(code: Int?) = when (code) {
        401, 403 -> "（检查豆包 key：管线 → API keys）"
        else -> ""
    }

    private val client by lazy { OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build() }

    /**
     * One blocking exchange on a fresh session: onOpen(ws) once it's created; events go to onEvent until it returns
     * true (done). Throws AiError on failure or after timeoutMs.
     */
    private fun exchange(key: String?, system: String, voice: String, timeoutMs: Long,
                         onOpen: (WebSocket) -> Unit, onEvent: (JSONObject) -> Boolean) {
        if (key == null) throw AiError("豆包 API key not set (管线 → API keys)")
        val q = LinkedBlockingQueue<Any>()
        val ws = client.newWebSocket(Request.Builder().url(URL).header("X-Api-Key", key).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(sessionCreate(system, voice).toString())
                }
                override fun onMessage(webSocket: WebSocket, text: String) { q.put(text) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    q.put(AiError("豆包: closed $code ${reason.take(120)}"))
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    q.put(AiError("豆包: ${response?.code?.let { "$it " } ?: ""}${t.message ?: t.javaClass.simpleName}" +
                        hint(response?.code)))
                }
            })
        val end = System.currentTimeMillis() + timeoutMs
        try {
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) throw AiError("豆包: no answer in ${timeoutMs / 1000} s")
                val m = q.poll(minOf(left, 500), TimeUnit.MILLISECONDS)
                if (m == null) {   // a tick, for waits with no event to end them
                    if (onEvent(JSONObject().put("type", "tick"))) return
                    continue
                }
                if (m is AiError) throw m
                val e = JSONObject(m as String)
                when (e.optString("type")) {
                    "session.created" -> {
                        ws.send(JSONObject().put("type", "input_audio_mute.commit").toString())
                        onOpen(ws)
                        if (onEvent(e)) return
                    }
                    "error" -> throw AiError("豆包: " + (e.optJSONObject("error")?.optString("message") ?: m).take(200))
                    else -> if (onEvent(e)) return
                }
            }
        } finally {
            try { ws.send(JSONObject().put("type", "session.close").toString()) } catch (_: Exception) {}
            ws.close(1000, null)
        }
    }

    fun provider(key: () -> String?) = Provider(
        id = "doubao",
        name = "豆包",
        asr = object : AsrEngine {
            /**
             * 0.3 s of silence, the take, then silence until the last utterance's transcript is in (up to 3 s),
             * all at real-time pace (the service needs that): about the take's length plus 1.5 s. Its own voice
             * detection ends an utterance (after ~1 s of silence); input_audio_buffer.commit doesn't. In Live
             * mode the audio goes while the user talks instead.
             */
            override fun transcribe(pcm: ShortArray, rate: Int, model: String, prompt: String): String {
                val x = Resampler(rate, 16000).push(pcm, pcm.size)
                val texts = ArrayList<String>()
                val open = HashSet<String>()
                val stop = java.util.concurrent.atomic.AtomicBoolean(false)
                val sentAll = java.util.concurrent.atomic.AtomicBoolean(false)
                exchange(key(), "", voices[0], x.size / 16 + 20_000L, onOpen = { ws ->
                    Thread {
                        ws.send(JSONObject().put("type", "input_audio_unmute.commit").toString())
                        val lead = DuplexSession.LEAD_CHUNKS * 320
                        val b = ByteBuffer.allocate((lead + x.size) * 2).order(ByteOrder.LITTLE_ENDIAN)
                        b.position(lead * 2)
                        b.asShortBuffer().put(x)
                        val bytes = b.array()
                        val zeros = Base64.encodeToString(ByteArray(640), Base64.NO_WRAP)
                        val t0 = System.nanoTime()
                        var i = 0
                        var k = 0
                        while (!stop.get()) {
                            val n = minOf(640, bytes.size - i)
                            val data = if (n > 0) Base64.encodeToString(bytes, i, n, Base64.NO_WRAP) else zeros
                            ws.send(JSONObject().put("type", "input_audio_buffer.append").put("audio", data).toString())
                            if (n > 0) i += n else if (++k * 20L >= DuplexSession.TAIL_MS) break
                            if (i >= bytes.size) sentAll.set(true)
                            val due = t0 + (i + k * 640L) / 32 * 1_000_000   // 32 bytes per ms
                            val wait = (due - System.nanoTime()) / 1_000_000
                            if (wait > 0) Thread.sleep(wait)
                        }
                        sentAll.set(true)
                        stop.set(true)
                    }.start()
                }) { e ->
                    when (e.optString("type")) {
                        "conversation.item.input_audio_transcription.started" -> open.add(e.optString("item_id"))
                        "conversation.item.input_audio_transcription.completed" -> {
                            open.remove(e.optString("item_id"))
                            texts.add(e.optString("text"))
                        }
                        "conversation.item.input_audio_transcription.failed" -> open.remove(e.optString("item_id"))
                    }
                    // Done: the take is all sent and every utterance it heard is final; or the trailing silence
                    // ran out with nothing heard (its voice detection can reject a faint whisper): empty.
                    val end = sentAll.get() && open.isEmpty() && (texts.isNotEmpty() || stop.get())
                    if (end) stop.set(true)
                    end
                }
                stop.set(true)
                return texts.joinToString("").trim()
            }
        },
        llm = null,
        tts = object : TtsEngine {
            override fun speak(text: String, model: String, voice: String): Speech {
                val parts = ArrayList<ShortArray>()
                speakStream(text, model, voice) { p, _ -> parts.add(p) }
                val all = ShortArray(parts.sumOf { it.size })
                var o = 0
                for (p in parts) { System.arraycopy(p, 0, all, o, p.size); o += p.size }
                return Speech(all, 24000)
            }

            /**
             * The text spoken as given: speech_text_buffer.commit (meant for a greeting) on a fresh session. Its
             * "replacement" events say nothing on a fresh session (measured); this one reads the text word for
             * word (checked by transcribing the result back), first audio in ~0.1 s.
             */
            override fun speakStream(text: String, model: String, voice: String, onPcm: (ShortArray, Int) -> Unit) {
                var got = false
                exchange(key(), "", voice, 30_000, onOpen = { ws ->
                    ws.send(JSONObject().put("type", "speech_text_buffer.commit").put("text", text).toString())
                }) { e ->
                    when (e.optString("type")) {
                        "response.output_audio.delta" -> {
                            val b = Base64.decode(e.optString("delta"), Base64.DEFAULT)
                            val pcm = ShortArray(b.size / 2)
                            ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                            if (pcm.isNotEmpty()) {
                                got = true
                                onPcm(pcm, 24000)
                            }
                            false
                        }
                        "response.output_audio.done" -> true
                        else -> false
                    }
                }
                if (!got) throw AiError("豆包 TTS returned no audio")
            }
        },
        asrModels = listOf("seeduplex"),
        llmModels = emptyList(),
        ttsModels = listOf("seeduplex-tts"),
        voices = voices,
        // 「测试并取得模型」: opens a session (checks the key); the model is fixed.
        listModels = {
            exchange(key(), "", voices[0], 10_000, onOpen = { }) { it.optString("type") == "session.created" }
            listOf("seeduplex")
        },
    )
}
