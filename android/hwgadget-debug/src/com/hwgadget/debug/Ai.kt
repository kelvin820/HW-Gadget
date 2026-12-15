package com.hwgadget.debug

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * The AI pipeline's pluggable parts: speech to text (ASR), the conversation model (LLM), text to speech (TTS).
 * Each provider implements the ones it offers; AiConfig picks provider + model for each step. Calls block (run them
 * off the main thread) and throw AiError with a readable message.
 */
class AiError(msg: String) : Exception(msg)

interface AsrEngine {
    /** pcm: 16-bit mono at rate. */
    fun transcribe(pcm: ShortArray, rate: Int, model: String, prompt: String): String
}

data class ChatMsg(val fromUser: Boolean, val text: String)

interface LlmEngine {
    fun reply(history: List<ChatMsg>, model: String, system: String): String

    /** The reply as it's generated: onText gets each new piece; returns the whole. Default: all at once. */
    fun replyStream(history: List<ChatMsg>, model: String, system: String, onText: (String) -> Unit): String =
        reply(history, model, system).also(onText)
}

class Speech(val pcm: ShortArray, val rate: Int)

interface TtsEngine {
    /** One request: text at most SentenceSplitter.MAX_TTS_CHARS long (say() cuts longer text). */
    fun speak(text: String, model: String, voice: String): Speech

    /** The speech as it's synthesized: onPcm gets each piece (16-bit mono at rate). Default: all at once. */
    fun speakStream(text: String, model: String, voice: String, onPcm: (ShortArray, Int) -> Unit) {
        val s = speak(text, model, voice)
        onPcm(s.pcm, s.rate)
    }
}

/** Any length of text: spoken piece by piece (a TTS request has a length limit), joined into one. */
fun TtsEngine.say(text: String, model: String, voice: String): Speech {
    val parts = SentenceSplitter.chunks(text).map { speak(it, model, voice) }
    if (parts.size == 1) return parts[0]
    val rate = parts[0].rate
    val all = ShortArray(parts.sumOf { it.pcm.size })
    var o = 0
    for (p in parts) {
        System.arraycopy(p.pcm, 0, all, o, p.pcm.size)   // the same model and voice: the same rate
        o += p.pcm.size
    }
    return Speech(all, rate)
}

/** The same, streamed: each piece's audio as it comes. */
fun TtsEngine.sayStream(text: String, model: String, voice: String, onPcm: (ShortArray, Int) -> Unit) {
    for (piece in SentenceSplitter.chunks(text)) speakStream(piece, model, voice, onPcm)
}

/** A provider: what it offers, its default models, and the key it needs. */
class Provider(
    val id: String,
    val name: String,
    val asr: AsrEngine?,
    val llm: LlmEngine?,
    val tts: TtsEngine?,
    val asrModels: List<String>,
    val llmModels: List<String>,
    val ttsModels: List<String>,
    val voices: List<String>,
    /** The models the service lists for this key (for the pickers), or null if it can't. */
    val listModels: (() -> List<String>)?,
)

/**
 * Which provider and model each step uses, and the prompts; kept in prefs. API keys live apart (keys), entered by the
 * user in the app, never logged.
 */
data class AiConfig(
    /** "cascade": ASR -> LLM -> TTS, each pluggable. "live": one speech-to-speech model (Gemini Live), fed while the
     * user talks: the fastest answer, but no separate ASR/LLM/TTS choice. */
    val mode: String = "cascade",
    val liveModel: String = LiveSession.models.first(),
    val asrProvider: String = "gemini",
    val asrModel: String = "gemini-3.5-flash-lite",
    val asrPrompt: String = DEFAULT_ASR_PROMPT,
    /** Run the processing chain (Dsp.kt) on the take before ASR. */
    val asrProcessed: Boolean = false,
    val llmProvider: String = "gemini",
    val llmModel: String = "gemini-3.5-flash-lite",
    val system: String = DEFAULT_SYSTEM,
    /** How many earlier turns go with each request. */
    val historyTurns: Int = 6,
    val ttsProvider: String = "gemini",
    val ttsModel: String = "gemini-3.8-flash-tts",
    val ttsVoice: String = "Kore",
    val ttsOn: Boolean = true,
    /** Where replies play: an output label from Player.outputs(), null = the system's choice. */
    val output: String? = null,
    /**
     * Streaming: the reply is spoken sentence by sentence while the model still writes, each sentence's audio
     * played as it arrives. Off: each step waits for the whole of the one before (simpler to time).
     */
    val stream: Boolean = true,
    /** Extra ASR models the lab runs side by side, comma-separated. */
    val compareModels: String = "gemini-3.8-flash, gemini-3.5-transcribe",
    /** A cloud TTS that fails (quota, network) is spoken by the phone's own engine instead (AndroidTts). */
    val ttsFallback: Boolean = true,
    /**
     * The whisper hint added to the ASR prompt: "off", "auto" (when the take has no pitch: Dsp.voicedShare) or
     * "always".
     */
    val whisperMode: String = "auto",
    val whisperHint: String = DEFAULT_WHISPER_HINT,
    /** Who answers in Live mode: "gemini" (Gemini Live, liveModel) or "doubao" (Seeduplex, voice liveVoice). */
    val liveProvider: String = "gemini",
    /** Doubao's voice in Live mode (Gemini Live uses ttsVoice). */
    val liveVoice: String = Doubao.voices.first(),
) {
    fun toJson(): String = JSONObject().apply {
        put("mode", mode); put("liveModel", liveModel); put("liveProvider", liveProvider); put("liveVoice", liveVoice)
        put("asrProvider", asrProvider); put("asrModel", asrModel); put("asrPrompt", asrPrompt)
        put("asrProcessed", asrProcessed)
        put("llmProvider", llmProvider); put("llmModel", llmModel); put("system", system)
        put("historyTurns", historyTurns)
        put("ttsProvider", ttsProvider); put("ttsModel", ttsModel); put("ttsVoice", ttsVoice); put("ttsOn", ttsOn)
        put("output", output ?: JSONObject.NULL); put("stream", stream); put("compareModels", compareModels)
        put("ttsFallback", ttsFallback); put("whisperMode", whisperMode); put("whisperHint", whisperHint)
    }.toString()

    val live get() = mode == "live"

    fun summary() = if (live) {
        if (liveProvider == "doubao") "豆包实时 (Seeduplex) · ${liveVoice.removeSuffix("_jupiter_bigtts")}"
        else "Gemini Live · $liveModel · $ttsVoice"
    } else
        "${Ai.provider(asrProvider)?.name ?: asrProvider} ASR → $llmModel" +
            if (ttsOn) " → ${Ai.provider(ttsProvider)?.name ?: ttsProvider} TTS" else ""

    companion object {
        const val DEFAULT_ASR_PROMPT = "Transcribe this audio exactly as spoken, in the language spoken (Chinese in " +
            "simplified characters). It may be whispered. Output only the transcript, no notes. If nothing is said, " +
            "output nothing."
        const val DEFAULT_WHISPER_HINT = "The speaker is whispering, so there is no pitch and Mandarin tones can't " +
            "be heard. Work out each word from the consonants, the vowels and the context: pick the words that make " +
            "the most sense together, don't leave out quiet words, and write numbers in Chinese characters."
        const val DEFAULT_SYSTEM = "你是用户耳机里的语音助手。回答简短、口语化，一般一到三句话，不用 Markdown、列表或表情符号，" +
            "因为回答会被朗读出来。用户用什么语言，就用什么语言回答。"

        /** Gemini 2.x names (2.5 Flash / Pro and their TTS / Live previews, 2.0): gone for new keys. */
        private val RETIRED = listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-", "gemini-live-2.5")

        fun fromJson(s: String?): AiConfig {
            if (s == null) return AiConfig()
            return try {
                val j = JSONObject(s)
                val d = AiConfig()
                // Models Google has retired for new keys (404 "no longer available"): the current default instead.
                for ((k, v) in listOf("asrModel" to d.asrModel, "llmModel" to d.llmModel, "ttsModel" to d.ttsModel,
                        "liveModel" to d.liveModel))
                    if (j.optString(k).let { m -> RETIRED.any { m.startsWith(it) } }) j.put(k, v)
                if (RETIRED.any { j.optString("compareModels").contains(it) }) j.put("compareModels", d.compareModels)
                AiConfig(
                    j.optString("mode", d.mode), j.optString("liveModel", d.liveModel),
                    j.optString("asrProvider", d.asrProvider), j.optString("asrModel", d.asrModel),
                    j.optString("asrPrompt", d.asrPrompt), j.optBoolean("asrProcessed", d.asrProcessed),
                    j.optString("llmProvider", d.llmProvider), j.optString("llmModel", d.llmModel),
                    j.optString("system", d.system), j.optInt("historyTurns", d.historyTurns),
                    j.optString("ttsProvider", d.ttsProvider), j.optString("ttsModel", d.ttsModel),
                    j.optString("ttsVoice", d.ttsVoice), j.optBoolean("ttsOn", d.ttsOn),
                    if (j.isNull("output")) null else j.optString("output"),
                    j.optBoolean("stream", d.stream), j.optString("compareModels", d.compareModels),
                    j.optBoolean("ttsFallback", d.ttsFallback),
                    whisperMode = j.optString("whisperMode", d.whisperMode),
                    whisperHint = j.optString("whisperHint", d.whisperHint),
                    liveProvider = j.optString("liveProvider", d.liveProvider),
                    liveVoice = j.optString("liveVoice", d.liveVoice))
            } catch (_: Exception) {
                AiConfig()
            }
        }
    }
}

object Ai {
    private lateinit var prefs: SharedPreferences
    private lateinit var keyPrefs: SharedPreferences

    val providers: List<Provider> by lazy { listOf(Gemini.provider { key("gemini") }, Doubao.provider { key("doubao") },
        AndroidTts.provider) }

    fun provider(id: String) = providers.firstOrNull { it.id == id }

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("ai", Context.MODE_PRIVATE)
        keyPrefs = ctx.getSharedPreferences("ai_keys", Context.MODE_PRIVATE)
        AndroidTts.init(ctx)
    }

    var config: AiConfig
        get() = AiConfig.fromJson(prefs.getString("config", null))
        set(v) = prefs.edit().putString("config", v.toJson()).apply()

    /** The models the last 「测试并取得模型」 listed for this key (for the pickers, across restarts). */
    var fetchedModels: List<String>
        get() = prefs.getString("models", null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        set(v) = prefs.edit().putString("models", v.joinToString(",")).apply()

    fun key(provider: String): String? = keyPrefs.getString(provider, null)?.takeIf { it.isNotBlank() }
    fun setKey(provider: String, key: String) = keyPrefs.edit().putString(provider, key.trim()).apply()
    fun hasKey(provider: String) = key(provider) != null

    fun asr(c: AiConfig) = provider(c.asrProvider)?.asr ?: throw AiError("no ASR in ${c.asrProvider}")
    /** Whether a take sounds whispered: under 25% of its speech frames have a pitch (null: too little speech). */
    fun isWhisper(pcm: ShortArray, rate: Int): Boolean? {
        val (share, frames) = Dsp.voicedShare(pcm, rate)
        return if (frames < 20) null else share < 0.25
    }

    /** The ASR prompt for this take: c.asrPrompt, plus the whisper hint as c.whisperMode says. */
    fun withHint(c: AiConfig) = c.asrPrompt + "\n" + c.whisperHint

    fun asrPrompt(c: AiConfig, pcm: ShortArray, rate: Int): String = when (c.whisperMode) {
        "always" -> withHint(c)
        "auto" -> if (isWhisper(pcm, rate) == true) withHint(c) else c.asrPrompt
        else -> c.asrPrompt
    }

    fun llm(c: AiConfig) = provider(c.llmProvider)?.llm ?: throw AiError("no LLM in ${c.llmProvider}")
    /** The TTS for c: a cloud one wrapped with the phone's own as its fallback when c.ttsFallback. */
    fun tts(c: AiConfig): TtsEngine {
        val e = provider(c.ttsProvider)?.tts ?: throw AiError("no TTS in ${c.ttsProvider}")
        return if (c.ttsFallback && c.ttsProvider != AndroidTts.provider.id) FallbackTts(e) else e
    }
}
