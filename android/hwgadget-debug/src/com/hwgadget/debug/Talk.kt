package com.hwgadget.debug

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * One exchange: what was said (a recording, or typed), what ASR heard, the model's reply and its speech, with each
 * step's time. Compose state, so the chat redraws as the steps land.
 */
class Turn(val id: Long, val source: String, audioPath: String?, val rate: Int, val format: String) {
    /** The user's recording (a Live turn gets it when the take is saved, after the press). */
    var audio by mutableStateOf(audioPath)
    var heard by mutableStateOf<String?>(null)
    var reply by mutableStateOf<String?>(null)
    var speech by mutableStateOf<String?>(null)
    var asrMs by mutableStateOf(0L)
    var llmMs by mutableStateOf(0L)
    var ttsMs by mutableStateOf(0L)
    /** Streaming: from the turn's start (the talk button up, or the text sent) to the reply's first word / sound. */
    var firstTextMs by mutableStateOf(0L)
    var firstAudioMs by mutableStateOf(0L)
    /** Pipeline label at the time: which models answered. */
    var via by mutableStateOf("")
    var stage by mutableStateOf("")
    var error by mutableStateOf<String?>(null)

    val totalMs get() = asrMs + llmMs + ttsMs

    fun toJson(): JSONObject = JSONObject().put("id", id).put("source", source).put("audio", audio ?: JSONObject.NULL)
        .put("rate", rate).put("format", format).put("heard", heard ?: JSONObject.NULL)
        .put("reply", reply ?: JSONObject.NULL).put("speech", speech ?: JSONObject.NULL)
        .put("asrMs", asrMs).put("llmMs", llmMs).put("ttsMs", ttsMs).put("via", via)
        .put("firstTextMs", firstTextMs).put("firstAudioMs", firstAudioMs)
        .put("error", error ?: JSONObject.NULL)

    companion object {
        fun fromJson(j: JSONObject) = Turn(j.getLong("id"), j.optString("source"),
            j.optString("audio").takeIf { !j.isNull("audio") }, j.optInt("rate", 16000), j.optString("format")).apply {
            heard = j.optString("heard").takeIf { !j.isNull("heard") }
            reply = j.optString("reply").takeIf { !j.isNull("reply") }
            speech = j.optString("speech").takeIf { !j.isNull("speech") }
            asrMs = j.optLong("asrMs"); llmMs = j.optLong("llmMs"); ttsMs = j.optLong("ttsMs")
            firstTextMs = j.optLong("firstTextMs"); firstAudioMs = j.optLong("firstAudioMs")
            via = j.optString("via")
            error = j.optString("error").takeIf { !j.isNull("error") }
        }
    }
}

/**
 * The conversation: each push-to-talk turn (box or phone mic) or typed line goes ASR -> LLM -> TTS, one at a time, and
 * the reply plays on the chosen output. Kept in conversation.json.
 */
object Talk {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    /** Streaming: each sentence's TTS, in order, while the model writes the next. */
    private val ttsExec = Executors.newSingleThreadExecutor()
    @Volatile private var session: ReplyOut? = null
    private lateinit var file: File
    private lateinit var ttsDir: File
    private lateinit var player: Player
    private var started = false

    val turns = mutableStateListOf<Turn>()
    /** Off: takes are only recorded (the lab), no AI calls. */
    var auto by mutableStateOf(true)
    var busy by mutableStateOf(false)
        private set

    fun init(ctx: Context) {
        if (started) return
        started = true
        Ai.init(ctx)
        file = File(ctx.filesDir, "conversation.json")
        ttsDir = File(ctx.filesDir, "tts").apply { mkdirs() }
        player = Player(ctx)
        auto = ctx.getSharedPreferences("hwgadget", Context.MODE_PRIVATE).getBoolean("talk_auto", true)
        try {
            val a = JSONArray(file.readText())
            for (i in 0 until a.length()) turns.add(Turn.fromJson(a.getJSONObject(i)))
        } catch (_: Exception) {}
    }

    fun setAuto(ctx: Context, on: Boolean) {
        auto = on
        ctx.getSharedPreferences("hwgadget", Context.MODE_PRIVATE).edit().putBoolean("talk_auto", on).apply()
    }

    /** A take just saved (Hub): answer it if the conversation is on. */
    fun onRecording(r: Recording, source: String) {
        if (!auto) return
        liveTurn?.let { lt ->   // Live: the turn was answered as it was spoken; it just gets its recording
            if (lt.source == source && lt.audio == null) {
                lt.audio = r.file.path
                save()
                return
            }
        }
        if (Ai.config.live) return
        val t = Turn(System.currentTimeMillis(), source, r.file.path, r.rate, r.format)
        turns.add(t)
        run(t) { c ->
            var pcm = r.pcm()
            val prompt = Ai.asrPrompt(c, pcm, r.rate)   // judged on the raw take (re-voicing would hide a whisper)
            if (c.asrProcessed && Hub.dsp.anyOn) pcm = Dsp.Chain(r.rate, Hub.dsp).processAll(pcm)
            main.post { t.stage = "识别中…" }
            val t0 = System.nanoTime()
            val heard = Ai.asr(c).transcribe(pcm, r.rate, c.asrModel, prompt)
            main.post {
                t.asrMs = (System.nanoTime() - t0) / 1_000_000
                t.heard = heard
            }
            heard
        }
    }

    // ---- Live (LiveSession): the audio goes to the model while the user talks ----

    private var live: LiveLink? = null
    /** The turn the Live answer belongs to: the latest press. Main thread. */
    private var liveTurn: Turn? = null
    private var liveSp: ReplyOut? = null
    private val livePieces = ArrayList<ShortArray>()
    private var liveRate = 24000
    private var liveEndNs = 0L
    private var liveStartNs = 0L
    @Volatile private var liveFeeding: LiveLink? = null

    /** Closes the Live session (its provider, voice or prompt changed): the next press opens a new one. Main thread. */
    fun resetLive() {
        live?.close()
        live = null
        prewarm()
    }

    /** Opens the Live session ahead of the first press (the handshake takes a moment). Main thread. */
    fun prewarm() {
        if (auto && Ai.config.live && live?.open != true) session()
    }

    private fun session(): LiveLink? {
        live?.takeIf { it.open }?.let { return it }
        val c = Ai.config
        val key = Ai.key(c.liveProvider) ?: return null
        val s = if (c.liveProvider == "doubao") DuplexSession(key, c.system, c.liveVoice, liveListener)
            else LiveSession(key, c.liveModel, c.system, c.ttsVoice, liveListener)
        live = s
        s.connect()
        return s
    }

    private val liveListener = object : LiveSession.Listener {
        override fun onInputText(text: String) = post { t ->
            t.heard = if (text.startsWith(DuplexSession.REPLACE)) text.substring(1) else (t.heard ?: "") + text
            if (t.asrMs == 0L && liveEndNs > 0) t.asrMs = (System.nanoTime() - liveEndNs) / 1_000_000
        }
        // Until this press ends, answer text/audio/turnComplete are the tail of the answer it cut off: dropped.
        override fun onOutputText(text: String) = post { t ->
            if (liveEndNs == 0L) return@post
            if (t.firstTextMs == 0L && liveEndNs > 0) t.firstTextMs = (System.nanoTime() - liveEndNs) / 1_000_000
            t.reply = (t.reply ?: "") + text
        }
        override fun onAudio(pcm: ShortArray, rate: Int) {
            main.post {
                val t = liveTurn ?: return@post
                if (liveEndNs == 0L) return@post
                var sp = liveSp
                if (sp == null || sp.stopped) {
                    if (sp?.stopped == true) return@post   // talked over: the rest of this answer is dropped
                    val endNs = liveEndNs
                    sp = replyOut(Ai.config.output) {
                        val ms = (System.nanoTime() - endNs) / 1_000_000
                        main.post { if (t.firstAudioMs == 0L) t.firstAudioMs = ms }
                    }
                    liveSp = sp
                    session = sp
                    t.stage = "朗读中…"
                }
                sp.push(pcm, rate)
                livePieces.add(pcm)
                liveRate = rate
            }
        }
        override fun onTurnComplete() = post { t ->
            if (liveEndNs == 0L) return@post
            liveSp?.finish()
            liveSp = null
            if (liveEndNs > 0) t.llmMs = (System.nanoTime() - liveEndNs) / 1_000_000
            t.reply = t.reply?.trim()
            t.heard = t.heard?.trim()
            if (t.heard.isNullOrEmpty() && t.reply.isNullOrEmpty()) t.error = "没听到内容"
            t.stage = ""
            busy = false
            saveLiveSpeech(t)
            save()
        }
        override fun onInterrupted() = post { _ ->
            liveSp?.stop()
            liveSp = null
        }
        override fun onClosed(why: String?) {
            main.post {
                if (live?.open == false) live = null
                val t = liveTurn
                if (why != null && t != null && t.stage.isNotEmpty()) {
                    t.error = why
                    t.stage = ""
                    busy = false
                    save()
                } else if (why != null) Hub.log(why)
            }
        }

        private fun post(f: (Turn) -> Unit) {
            main.post { liveTurn?.let(f) }
        }
    }

    private fun saveLiveSpeech(t: Turn) {
        val all = livePieces.toList()
        livePieces.clear()
        val n = all.sumOf { it.size }
        if (n == 0) return
        val pcm = ShortArray(n)
        var o = 0
        for (p in all) { System.arraycopy(p, 0, pcm, o, p.size); o += p.size }
        val f = File(ttsDir, "${t.id}.wav")
        val rate = liveRate
        worker.execute { Wav.write(f, pcm, rate) }
        t.speech = f.path
    }

    /**
     * A press began (the box's button, or the phone's): in Live mode, opens the turn and returns true; its audio
     * then goes to liveAudio, and liveStop ends it. Main thread.
     */
    fun liveBegin(source: String, rate: Int, format: String): Boolean {
        if (!auto || !Ai.config.live) return false
        stopPlayback()
        liveSp = null
        liveTurn?.let { old ->   // an answer cut short by this press
            if (old.stage.isNotEmpty()) {
                old.stage = ""
                saveLiveSpeech(old)
            }
        }
        livePieces.clear()
        val t = Turn(System.currentTimeMillis(), source, null, rate, format)
        t.via = Ai.config.summary()
        turns.add(t)
        liveTurn = t
        liveEndNs = 0
        liveStartNs = System.nanoTime()
        val s = session()
        if (s == null) {
            t.error = "${Ai.provider(Ai.config.liveProvider)?.name ?: "Gemini"} API key not set (管线 → API keys)"
            return false
        }
        t.stage = "聆听中…"
        busy = true
        s.activityStart()
        liveFeeding = s
        return true
    }

    /** The press's audio as it comes (any thread). */
    fun liveAudio(pcm: ShortArray, n: Int, rate: Int) {
        liveFeeding?.audio(pcm, n, rate)
    }

    /** The press ended: the model answers. Main thread. */
    fun liveStop() {
        val s = liveFeeding ?: return
        liveFeeding = null
        liveEndNs = System.nanoTime()
        s.activityEnd()
        liveTurn?.let { if (it.error == null) it.stage = "思考中…" }
    }

    fun sendText(text: String) {
        val t = Turn(System.currentTimeMillis(), "text", null, 0, "typed")
        t.heard = text
        turns.add(t)
        run(t) { text }
    }

    /** Asks the model again for a turn whose step failed (or to compare after a pipeline change). */
    fun retry(t: Turn) {
        val a = t.audio
        if (Ai.config.live && t.source != "text") {
            t.error = "Live 模式的回合无法重试：请再说一次"
            return
        }
        if (a != null && t.heard.isNullOrBlank()) {
            val f = File(a)
            if (!f.exists()) return
            t.error = null
            run(t) { c ->
                var pcm = Wav.read(f)
                val prompt = Ai.asrPrompt(c, pcm, t.rate)   // judged on the raw take (re-voicing would hide a whisper)
                if (c.asrProcessed && Hub.dsp.anyOn) pcm = Dsp.Chain(t.rate, Hub.dsp).processAll(pcm)
                main.post { t.stage = "识别中…" }
                val t0 = System.nanoTime()
                val heard = Ai.asr(c).transcribe(pcm, t.rate, c.asrModel, prompt)
                main.post { t.asrMs = (System.nanoTime() - t0) / 1_000_000; t.heard = heard }
                heard
            }
        } else {
            val text = t.heard ?: return
            t.error = null
            t.reply = null
            t.speech = null
            run(t) { text }
        }
    }

    private fun run(t: Turn, heard: (AiConfig) -> String) {
        busy = true
        val startNs = System.nanoTime()
        fun since() = (System.nanoTime() - startNs) / 1_000_000
        worker.execute {
            val c = Ai.config
            main.post {
                t.via = c.summary() + if (c.stream) " · 串流" else ""
                t.firstTextMs = 0
                t.firstAudioMs = 0
            }
            try {
                val text = heard(c)
                if (text.isBlank()) {
                    main.post { t.error = "没听到内容" }
                    return@execute
                }
                main.post { t.stage = "思考中…" }
                val history = ArrayList<ChatMsg>()
                val earlier = runOnMain { turns.takeWhile { it !== t }.filter { it.reply != null && it.heard != null } }
                for (e in earlier.takeLast(c.historyTurns)) {
                    history.add(ChatMsg(true, e.heard!!))
                    history.add(ChatMsg(false, e.reply!!))
                }
                history.add(ChatMsg(true, text))
                if (c.stream) streamReply(t, c, history, ::since) else wholeReply(t, c, history)
            } catch (e: Exception) {
                main.post { t.error = if (e is AiError) e.message else "${e.javaClass.simpleName}: ${e.message}" }
            } finally {
                main.post {
                    t.stage = ""
                    busy = false
                    save()
                }
            }
        }
    }

    /** Each step waits for the whole of the one before. */
    private fun wholeReply(t: Turn, c: AiConfig, history: List<ChatMsg>) {
        val t0 = System.nanoTime()
        val reply = Ai.llm(c).reply(history, c.llmModel, c.system)
        val llmMs = (System.nanoTime() - t0) / 1_000_000
        main.post { t.reply = reply; t.llmMs = llmMs }
        if (c.ttsOn && reply.isNotBlank()) {
            main.post { t.stage = "合成语音…" }
            val t1 = System.nanoTime()
            val engine = Ai.tts(c)
            val s = engine.say(reply, c.ttsModel, c.ttsVoice)
            noteFallback(t, engine)
            val ttsMs = (System.nanoTime() - t1) / 1_000_000
            val f = File(ttsDir, "${t.id}.wav")
            Wav.write(f, s.pcm, s.rate)
            main.post {
                t.speech = f.path
                t.ttsMs = ttsMs
                play(s.pcm, s.rate, c.output)
            }
        }
    }

    /**
     * The reply shows as it's written; each finished sentence goes to TTS (in order, on ttsExec) while the model
     * writes on, and its audio plays as it arrives. llmMs is the whole reply's writing; ttsMs what TTS took after it.
     */
    private fun streamReply(t: Turn, c: AiConfig, history: List<ChatMsg>, since: () -> Long) {
        session?.stop()
        val sp = if (c.ttsOn) replyOut(c.output) { val ms = since(); main.post { t.firstAudioMs = ms } } else null
        session = sp
        val tts = if (c.ttsOn) Ai.tts(c) else null
        val pieces = ArrayList<ShortArray>()
        var outRate = 24000
        var ttsError: String? = null
        val split = SentenceSplitter()
        // Sentences wait here while TTS is busy: the first goes alone (the first audio comes soonest), each later
        // request takes all that was written meanwhile (TTS quotas count requests, so a long reply is a few).
        val pending = StringBuilder()
        var draining = false
        fun drain() {
            while (true) {
                val text = synchronized(pending) {
                    if (pending.isEmpty()) { draining = false; return }
                    pending.toString().also { pending.setLength(0) }
                }
                if (sp == null || tts == null || sp.stopped || ttsError != null) continue
                try {
                    tts.sayStream(text, c.ttsModel, c.ttsVoice) { pcm, r ->
                        sp.push(pcm, r)
                        synchronized(pieces) { pieces.add(pcm) }
                        outRate = r
                    }
                } catch (e: Exception) {
                    ttsError = if (e is AiError) e.message else "${e.javaClass.simpleName}: ${e.message}"
                }
            }
        }
        fun speak(sentence: String) {
            if (sp == null || tts == null) return
            synchronized(pending) {
                val j = SentenceSplitter.join(pending.toString(), sentence)
                pending.setLength(0)
                pending.append(j)
                if (!draining) {
                    draining = true
                    ttsExec.execute { drain() }
                }
            }
        }

        val t0 = System.nanoTime()
        val sb = StringBuilder()
        val reply = Ai.llm(c).replyStream(history, c.llmModel, c.system) { piece ->
            if (sb.isEmpty()) {
                val ms = since()
                main.post { t.firstTextMs = ms }
            }
            sb.append(piece)
            val now = sb.toString()
            main.post { t.reply = now }
            for (s in split.feed(piece)) speak(s)
        }
        split.flush()?.let { speak(it) }
        val llmEnd = System.nanoTime()
        main.post {
            t.reply = reply
            t.llmMs = (llmEnd - t0) / 1_000_000
            if (sp != null) t.stage = "朗读中…"
        }
        if (sp == null) return
        // Wait for the sentences' TTS (queued in order behind them), then let the output play out.
        val done = java.util.concurrent.CountDownLatch(1)
        ttsExec.execute { done.countDown() }
        done.await()
        sp.finish()
        val ttsMs = (System.nanoTime() - llmEnd) / 1_000_000
        val all = synchronized(pieces) { pieces.toList() }
        val n = all.sumOf { it.size }
        if (n > 0) {
            val pcm = ShortArray(n)
            var o = 0
            for (p in all) { System.arraycopy(p, 0, pcm, o, p.size); o += p.size }
            val f = File(ttsDir, "${t.id}.wav")
            Wav.write(f, pcm, outRate)
            main.post { t.speech = f.path }
        }
        main.post { t.ttsMs = ttsMs }
        noteFallback(t, tts)
        ttsError?.let { throw AiError("TTS: $it") }
    }

    /** A reply the phone's own voice spoke (the cloud TTS failed): said in the turn's line, with why. */
    private fun noteFallback(t: Turn, engine: TtsEngine?) {
        val why = (engine as? FallbackTts)?.reason ?: return
        main.post { t.via += " · 备用语音（$why）" }
    }

    private fun <T> runOnMain(f: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return f()
        val q = java.util.concurrent.ArrayBlockingQueue<Result<T>>(1)
        main.post { q.put(runCatching(f)) }
        return q.take().getOrThrow()
    }

    /**
     * A reply's output: the box's speaker when that's the chosen output and the box can take a stream, else a
     * phone output (the chosen one, or the system's).
     */
    private fun replyOut(label: String?, onFirst: () -> Unit): ReplyOut {
        if (label == BoxSpeaker.LABEL) {
            val ble = Hub.ble
            if (ble.isReady && Mg.CMD_STREAM_AUDIO in ble.features) return BoxSpeaker(ble, onFirst) { line -> main.post { Hub.log(line) } }
            val why = if (!ble.isReady) "box speaker: no box connected, playing on the phone"
                else "box speaker: this box lists no stream_audio, playing on the phone"
            main.post { Hub.log(why) }
        }
        val device = player.outputs().firstOrNull { it.label == label }?.device
        return StreamPlayer(device, onFirst)
    }

    fun play(pcm: ShortArray, rate: Int, outputLabel: String?) {
        if (outputLabel == BoxSpeaker.LABEL) {
            player.stop()
            session?.stop()
            val b = replyOut(outputLabel) {}
            session = b
            b.push(pcm, rate)
            b.finish()
            return
        }
        val out = player.outputs().firstOrNull { it.label == outputLabel }
        player.play(pcm, rate, out?.device)
    }

    fun playFile(path: String?, outputLabel: String? = Ai.config.output) {
        val f = path?.let { File(it) }?.takeIf { it.exists() } ?: return
        play(Wav.read(f), Wav.rate(f), outputLabel)
    }

    /** Silences any reply playing (the user talks over it); its text and the rest of the turn go on. */
    fun stopPlayback() {
        session?.stop()
        liveSp?.stop()
        player.stop()
    }

    /** Reply outputs: the phone's, then the connected box's speaker. */
    fun outputs() = player.outputs() + Player.Output(BoxSpeaker.LABEL, null)

    fun clear() {
        stopPlayback()
        for (t in turns) t.speech?.let { File(it).delete() }
        turns.clear()
        save()
    }

    private fun save() {
        val a = JSONArray()
        for (t in turns) a.put(t.toJson())
        worker.execute { file.writeText(a.toString()) }
    }
}
