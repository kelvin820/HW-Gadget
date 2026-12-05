package com.hwgadget.debug

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Google's Gemini API (generativelanguage.googleapis.com, v1beta REST): audio in for ASR, text chat, and the TTS
 * models' audio out (16-bit PCM, 24 kHz). The key goes in a header, never in the URL or a log.
 */
object Gemini {
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"

    fun provider(key: () -> String?) = Provider(
        id = "gemini",
        name = "Gemini",
        asr = object : AsrEngine {
            override fun transcribe(pcm: ShortArray, rate: Int, model: String, prompt: String): String {
                val wav = Base64.encodeToString(wavBytes(pcm, rate), Base64.NO_WRAP)
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
                        .put(JSONObject().put("text", prompt))
                        .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", wav))))))
                    .put("generationConfig", gen(model, JSONObject().put("temperature", 0)))
                return text(post(model, body, key()))
            }
        },
        llm = object : LlmEngine {
            override fun reply(history: List<ChatMsg>, model: String, system: String): String {
                val contents = JSONArray()
                for (m in history) contents.put(JSONObject().put("role", if (m.fromUser) "user" else "model")
                    .put("parts", JSONArray().put(JSONObject().put("text", m.text))))
                val body = JSONObject().put("contents", contents).put("generationConfig", gen(model, JSONObject()))
                if (system.isNotBlank()) body.put("systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                return text(post(model, body, key()))
            }

            override fun replyStream(history: List<ChatMsg>, model: String, system: String,
                                     onText: (String) -> Unit): String {
                val contents = JSONArray()
                for (m in history) contents.put(JSONObject().put("role", if (m.fromUser) "user" else "model")
                    .put("parts", JSONArray().put(JSONObject().put("text", m.text))))
                val body = JSONObject().put("contents", contents).put("generationConfig", gen(model, JSONObject()))
                if (system.isNotBlank()) body.put("systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                val all = StringBuilder()
                var last: JSONObject? = null
                sse(model, body, key()) { ev ->
                    last = ev
                    val parts = ev.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                        ?.optJSONArray("parts") ?: return@sse
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        val t = p.optString("text")
                        if (t.isNotEmpty() && !p.optBoolean("thought")) {
                            all.append(t)
                            onText(t)
                        }
                    }
                }
                if (all.isEmpty()) throw AiError("no answer: ${last?.let { finish(it) } ?: "empty stream"}")
                return all.toString().trim()
            }
        },
        tts = object : TtsEngine {
            override fun speak(text: String, model: String, voice: String): Speech {
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))))
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                            .put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
                val r = post(model, body, key())
                val part = r.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                    ?.optJSONArray("parts")?.let { ps -> (0 until ps.length()).map { ps.getJSONObject(it) } }
                    ?.firstOrNull { it.has("inlineData") || it.has("inline_data") }
                    ?: throw AiError("TTS returned no audio: ${finish(r)}")
                val data = part.optJSONObject("inlineData") ?: part.getJSONObject("inline_data")
                val mime = data.optString("mimeType", data.optString("mime_type", ""))
                val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                val bytes = Base64.decode(data.getString("data"), Base64.DEFAULT)
                val pcm = ShortArray(bytes.size / 2)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                return Speech(pcm, rate)
            }

            /** Streamed if the model streams audio; one piece if it answers only whole (then it's like speak). */
            override fun speakStream(text: String, model: String, voice: String, onPcm: (ShortArray, Int) -> Unit) {
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))))
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                            .put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
                var got = false
                var last: JSONObject? = null
                sse(model, body, key()) { ev ->
                    last = ev
                    val parts = ev.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                        ?.optJSONArray("parts") ?: return@sse
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        val data = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data") ?: continue
                        val pcm = decodePcm(data)
                        if (pcm.first.isNotEmpty()) {
                            got = true
                            onPcm(pcm.first, pcm.second)
                        }
                    }
                }
                if (!got) throw AiError("TTS returned no audio: ${last?.let { finish(it) } ?: "empty stream"}")
            }
        },
        asrModels = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.5-transcribe", "gemini-4-hydrogen"),
        llmModels = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-4-hydrogen",
            "gemini-4-neon"),
        ttsModels = listOf("gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts"),
        voices = listOf("Kore", "Puck", "Charon", "Aoede", "Leda", "Orus", "Zephyr", "Fenrir"),
        listModels = { listModels(key()) },
    )

    /** 2.5 models think first by default: off for speed (the others take their own defaults). */
    private fun gen(model: String, g: JSONObject): JSONObject {
        if (model.contains("2.5") && !model.contains("pro"))
            g.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        return g
    }

    private fun text(r: JSONObject): String {
        val parts = r.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw AiError("no answer: ${finish(r)}")
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (!p.optBoolean("thought")) sb.append(p.optString("text"))
        }
        return sb.toString().trim()
    }

    private fun finish(r: JSONObject): String =
        r.optJSONArray("candidates")?.optJSONObject(0)?.optString("finishReason")?.takeIf { it.isNotEmpty() }
            ?: r.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }
            ?: "empty response"

    private fun decodePcm(data: JSONObject): Pair<ShortArray, Int> {
        val mime = data.optString("mimeType", data.optString("mime_type", ""))
        val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
        val bytes = Base64.decode(data.getString("data"), Base64.DEFAULT)
        val pcm = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        return pcm to rate
    }

    /** streamGenerateContent as server-sent events: onEvent gets each JSON event as it arrives (the caller's thread). */
    private fun sse(model: String, body: JSONObject, key: String?, onEvent: (JSONObject) -> Unit) {
        if (key == null) throw AiError("Gemini API key not set (管线 → API keys)")
        val c = URL("$BASE/models/${model.removePrefix("models/")}:streamGenerateContent?alt=sse")
            .openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("x-goog-api-key", key)
        c.setRequestProperty("Content-Type", "application/json")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = try { c.responseCode } catch (e: java.io.IOException) { throw AiError("network: ${e.message}") }
            if (code !in 200..299) {
                val text = c.errorStream?.use { it.readBytes().decodeToString() } ?: ""
                val msg = try { JSONObject(text).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
                throw AiError("Gemini $code: ${short(code, msg, text)}" + hint(code, msg))
            }
            c.inputStream.bufferedReader().use { r -> Sse.read(r) { onEvent(JSONObject(it)) } }
        } finally {
            c.disconnect()
        }
    }

    private fun post(model: String, body: JSONObject, key: String?): JSONObject =
        request("$BASE/models/${model.removePrefix("models/")}:generateContent", body.toString(), key)

    private fun listModels(key: String?): List<String> {
        val r = request("$BASE/models?pageSize=1000", null, key)
        val a = r.optJSONArray("models") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }
            .filter { m -> m.optJSONArray("supportedGenerationMethods")?.toString()
                ?.let { it.contains("generateContent") || it.contains("bidiGenerateContent") } == true }
            .map { it.getString("name").removePrefix("models/") }
            .sorted()
    }

    private fun request(url: String, body: String?, key: String?): JSONObject {
        if (key == null) throw AiError("Gemini API key not set (管线 → API keys)")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.setRequestProperty("x-goog-api-key", key)
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = try { c.responseCode } catch (e: java.io.IOException) {
            throw AiError("network: ${e.message}")
        }
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
        c.disconnect()
        if (code !in 200..299) {
            val msg = try { JSONObject(text).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
            throw AiError("Gemini $code: ${short(code, msg, text)}" + hint(code, msg))
        }
        return JSONObject(text)
    }

    /** A retired or unknown model: where to pick another. */
    private fun hint(code: Int, msg: String?) = when {
        code == 404 || msg?.contains("no longer available") == true -> "（管线 → 测试并取得模型，换一个模型）"
        code == 429 -> "（等它重置、换一个模型，或确认这把 key 的项目已开启付费）"
        else -> ""
    }

    /** Google's message, first sentence only (a 429 runs to a page of links and metric names). */
    private fun short(code: Int, msg: String?, text: String): String {
        val m = msg ?: text.take(200)
        if (code != 429) return m
        val free = m.contains("free_tier") || m.contains("Free Tier")
        val limit = Regex("""limit: (\d+)""").find(m)?.groupValues?.get(1)
        val per = when {
            m.contains("per day", true) -> "每天"
            m.contains("per minute", true) -> "每分钟"
            else -> ""
        }
        val model = Regex("""model: ([\w.\-]+)""").find(m)?.groupValues?.get(1)
        val retry = Regex("""retry in ((\d+)h)?((\d+)m)?([\d.]+)s""").find(m)?.let { r ->
            val h = r.groupValues[2].toIntOrNull() ?: 0
            val mi = r.groupValues[4].toIntOrNull() ?: 0
            val s = r.groupValues[5].toDoubleOrNull()?.toInt() ?: 0
            if (h > 0) "约 $h 小时 $mi 分后" else if (mi > 0) "约 $mi 分钟后" else "$s 秒后"
        }
        return "配额已用完 (429)" + (if (free) " · 免费额度" else "") +
            (if (limit != null) " ${per}$limit 次" else "") + (model?.let { "（$it）" } ?: "") +
            (retry?.let { " · ${it}重置" } ?: "")
    }

    /** How long a 429 says to wait, in ms (null: it doesn't say). */
    fun retryMs(message: String?): Long? {
        val r = Regex("""约 (\d+) 小时 (\d+) 分后|约 (\d+) 分钟后|(\d+) 秒后""").find(message ?: return null) ?: return null
        val g = r.groupValues
        return when {
            g[1].isNotEmpty() -> (g[1].toLong() * 60 + g[2].toLong()) * 60_000
            g[3].isNotEmpty() -> g[3].toLong() * 60_000
            else -> g[4].toLong() * 1000
        }
    }

    fun wavBytes(pcm: ShortArray, rate: Int): ByteArray {
        val out = ByteArrayOutputStream(44 + pcm.size * 2)
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(pcm.size * 2)
        out.write(h.array())
        val b = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.asShortBuffer().put(pcm)
        out.write(b.array())
        return out.toByteArray()
    }
}
