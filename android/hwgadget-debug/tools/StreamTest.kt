// PC checks for the streaming pipeline's pure parts: SentenceSplitter and Sse. Run: tools/stream-test.sh
import com.hwgadget.debug.SentenceSplitter
import com.hwgadget.debug.Sse

var fails = 0
fun check(name: String, got: Any?, want: Any?) {
    val ok = got == want
    println("%-4s %s%s".format(if (ok) "ok" else "FAIL", name, if (ok) "" else "\n     got  $got\n     want $want"))
    if (!ok) fails++
}

fun split(chunks: List<String>): List<String> {
    val s = SentenceSplitter()
    val out = ArrayList<String>()
    for (c in chunks) out += s.feed(c)
    s.flush()?.let { out += it }
    return out
}

fun main() {
    // The model streams a few characters at a time.
    fun drip(text: String, n: Int = 3) = text.chunked(n)
    check("chinese sentences", split(drip("好的，明天早上八点提醒你带伞。下午可能下雨！要不要也设一个下班提醒？")),
        listOf("好的，明天早上八点提醒你带伞。", "下午可能下雨！", "要不要也设一个下班提醒？"))
    check("first piece splits at a comma once long enough", split(drip("今天下午三点左右，北京会有一场雷阵雨，记得带伞")),
        listOf("今天下午三点左右，", "北京会有一场雷阵雨，记得带伞"))
    check("english", split(drip("Sure. It will rain at 3 pm, so take an umbrella. Anything else?", 5)),
        listOf("Sure.", "It will rain at 3 pm, so take an umbrella.", "Anything else?"))
    check("tiny sentence joins the next", split(drip("好。我帮你记下来了。")), listOf("好。我帮你记下来了。"))
    check("closing quote stays", split(drip("他说：“明天见。”然后走了。")), listOf("他说：“明天见。”", "然后走了。"))
    check("decimal point doesn't split", split(drip("气温是23.5度。")), listOf("气温是23.5度。"))
    check("one chunk, several sentences", split(listOf("一。二三四五。六七八九十！")), listOf("一。二三四五。", "六七八九十！"))
    val long = "我们可以从三个方面来看这个问题，第一是成本，第二是时间，第三是风险，每一个都需要仔细评估才能做出决定，所以我建议先列个表"
    val parts = split(drip(long))
    check("long text splits at commas, nothing lost", parts.joinToString(""), long)
    check("long text pieces <= ~60 chars", parts.all { it.length <= 70 }, true)

    // SSE: events split across lines, blank-line separated, a trailing event without the blank line.
    val sse = "data: {\"a\":1}\n\ndata: {\"b\":\ndata: 2}\n\n: comment\ndata: {\"c\":3}\n"
    val got = ArrayList<String>()
    Sse.read(sse.reader().buffered()) { got += it }
    check("sse events", got, listOf("{\"a\":1}", "{\"b\":\n2}", "{\"c\":3}"))
    // TTS chunks: nothing lost, none over the limit, sentences packed together.
    val story = (1..40).joinToString("") { "这是第${it}句话，用来测试很长的回答会不会被切成合适的长度。" }
    val ch = SentenceSplitter.chunks(story, 150)
    check("tts chunks keep all text", ch.joinToString(""), story)
    check("tts chunks <= 150", ch.all { it.length <= 150 }, true)
    check("tts chunks packed (few requests)", ch.size <= story.length / 100 + 1, true)
    val run = "无标点".repeat(120)
    val rc = SentenceSplitter.chunks(run, 150)
    check("no punctuation: hard cut, nothing lost", rc.joinToString("") to rc.all { it.length <= 150 }, run to true)
    val en = (1..30).joinToString(" ") { "Sentence number $it is here." }
    check("english chunks keep words", SentenceSplitter.chunks(en).joinToString(" "), en)
    check("short text: one chunk", SentenceSplitter.chunks("你好。"), listOf("你好。"))
    val big = SentenceSplitter.chunks(story)
    val fewest = (story.length + 599) / 600
    check("default request size: few requests, all <= 600",
        (big.size in fewest..fewest + 1) to big.all { it.length <= 600 }, true to true)
    // Streaming: a long run without marks still comes out in pieces.
    check("stream hard cut", split(drip(run)).all { it.length <= 150 }, true)
    println(if (fails == 0) "all passed" else "$fails failed")
}
