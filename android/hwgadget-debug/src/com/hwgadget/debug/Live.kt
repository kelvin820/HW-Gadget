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
import java.util.concurrent.TimeUnit

/**
 * One Gemini Live API session (BidiGenerateContent over a WebSocket): speech in while the user talks, speech out as
 * the model answers, with both sides transcribed. The talk button marks each turn (activityStart / activityEnd: the
 * server's own voice detection is off), so a turn is exactly a press. The session keeps the conversation's context
 * until it closes (the server ends idle or long sessions; the next press opens a new one).
 *
 * Callbacks come on OkHttp's thread. The key goes in a header, never the URL or a log.
 */
class LiveSession(
    private val key: String,
    private val model: String,
    private val system: String,
    private val voice: String,
    private val listener: Listener,
) : LiveLink {
    interface Listener {
        fun onInputText(text: String)
        fun onOutputText(text: String)
        fun onAudio(pcm: ShortArray, rate: Int)
        fun onTurnComplete()
        fun onInterrupted()
        fun onClosed(why: String?)
    }

    @Volatile override var open = true
        private set
    @Volatile private var ready = false
    private val pending = ArrayList<String>()
    private var ws: WebSocket? = null
    /** Mic audio gathered to ~40 ms per message. */
    private val buf = java.io.ByteArrayOutputStream()
    private var bufRate = 16000

    override fun connect() {
        val req = Request.Builder()
            .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
            .header("x-goog-api-key", key)
            .build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(setup().toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = handle(bytes.utf8())

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                closed(if (code == 1000) null else "Live closed: $code ${reason.take(160)}")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val body = try { response?.body?.string() } catch (_: Exception) { null }
                closed("Live: ${response?.code?.let { "$it " } ?: ""}${t.message ?: t.javaClass.simpleName}" +
                    (body?.takeIf { it.isNotBlank() }?.let { " · ${it.take(160)}" } ?: ""))
            }
        })
    }

    private fun setup() = JSONObject().put("setup", JSONObject()
        .put("model", "models/" + model.removePrefix("models/"))
        .put("generationConfig", JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                .put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
        .apply {
            if (system.isNotBlank()) put("systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        }
        .put("inputAudioTranscription", JSONObject())
        .put("outputAudioTranscription", JSONObject())
        .put("realtimeInputConfig", JSONObject()
            .put("automaticActivityDetection", JSONObject().put("disabled", true))))

    private fun handle(text: String) {
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        if (m.has("setupComplete")) {
            val queued = synchronized(pending) {
                ready = true
                pending.toList().also { pending.clear() }
            }
            for (q in queued) ws?.send(q)
            return
        }
        m.optJSONObject("goAway")?.let { closed("Live: the server is ending the session (${it.optString("timeLeft")})") }
        val sc = m.optJSONObject("serverContent") ?: return
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let(listener::onInputText)
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let(listener::onOutputText)
        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val d = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                val rate = Regex("rate=(\\d+)").find(d.optString("mimeType"))?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                val b = Base64.decode(d.optString("data"), Base64.DEFAULT)
                val pcm = ShortArray(b.size / 2)
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                if (pcm.isNotEmpty()) listener.onAudio(pcm, rate)
            }
        }
        if (sc.optBoolean("interrupted")) listener.onInterrupted()
        if (sc.optBoolean("turnComplete")) listener.onTurnComplete()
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

    /** The user starts talking (the button went down). */
    override fun activityStart() = send(JSONObject().put("realtimeInput", JSONObject().put("activityStart", JSONObject())))

    /** Mic audio, any thread: 16-bit mono at rate. */
    override fun audio(pcm: ShortArray, n: Int, rate: Int) {
        val msg = synchronized(buf) {
            if (rate != bufRate && buf.size() > 0) flushLocked()?.let { send(it) }
            bufRate = rate
            for (i in 0 until n) {
                buf.write(pcm[i].toInt() and 0xff)
                buf.write(pcm[i].toInt() shr 8 and 0xff)
            }
            if (buf.size() >= rate * 2 / 25) flushLocked() else null
        }
        msg?.let { send(it) }
    }

    private fun flushLocked(): JSONObject? {
        if (buf.size() == 0) return null
        val data = Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP)
        buf.reset()
        return JSONObject().put("realtimeInput", JSONObject().put("audio",
            JSONObject().put("data", data).put("mimeType", "audio/pcm;rate=$bufRate")))
    }

    /** The user stopped (the button came up): the model answers now. */
    override fun activityEnd() {
        synchronized(buf) { flushLocked() }?.let { send(it) }
        send(JSONObject().put("realtimeInput", JSONObject().put("activityEnd", JSONObject())))
    }

    override fun close() {
        ws?.close(1000, null)
        closed(null)
    }

    private fun closed(why: String?) {
        if (!open) return
        open = false
        listener.onClosed(why)
    }

    companion object {
        private val client by lazy {
            OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
        }
        val models = listOf("gemini-4-live", "gemini-3.8-live", "gemini-3.1-flash-live-preview")
    }
}
