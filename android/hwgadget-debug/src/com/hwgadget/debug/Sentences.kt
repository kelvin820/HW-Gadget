package com.hwgadget.debug

/**
 * Cuts a reply streaming in into sentences for TTS: at 。！？!?；; and line ends, and at ". " in Latin text. The first
 * piece may end at a comma once it has a few words, so the first audio starts sooner; later ones split at a comma
 * only when long. Pieces too short to speak well wait for the next.
 */
class SentenceSplitter(private val firstMin: Int = 8, private val longAt: Int = 60, private val tiny: Int = 4,
                       private val hardMax: Int = MAX_TTS_CHARS) {
    private val buf = StringBuilder()
    private var first = true

    fun feed(text: String): List<String> {
        buf.append(text)
        val out = ArrayList<String>()
        while (true) {
            val cut = cutAt() ?: break
            val s = buf.substring(0, cut).trim()
            buf.delete(0, cut)
            if (s.length < tiny && buf.isNotEmpty()) {   // too short alone: keep it with the next
                buf.insert(0, s)
                if (cutAt()?.let { it <= s.length } != false) break
                continue
            }
            if (s.isNotEmpty()) {
                out.add(s)
                first = false
            }
        }
        return out
    }

    /** What's left at the end of the reply. */
    fun flush(): String? = buf.toString().trim().also { buf.setLength(0) }.ifEmpty { null }

    /** Where the next sentence ends (exclusive), or null if it hasn't yet. */
    private fun cutAt(): Int? {
        for (i in buf.indices) {
            val c = buf[i]
            if (c in "。！？!?；;\n…") {
                var j = i + 1
                while (j < buf.length && buf[j] in "。！？!?”\"』」)…") j++   // closing marks stay with it
                if (j > tiny || j == buf.length) return j
            }
            if (c == '.' && i + 1 < buf.length && buf[i + 1].isWhitespace() && i >= tiny) return i + 1
        }
        val commas = "，,、："
        if (first && buf.length >= firstMin) {
            val k = buf.indexOfFirst { it in commas }
            if (k >= firstMin - 1) return k + 1
        }
        if (buf.length >= longAt) {
            val k = buf.lastIndexOfAny(commas.toCharArray())
            if (k > tiny) return k + 1
        }
        // No mark at all for too long (a TTS request has a length limit): at the last space, else just there.
        if (buf.length >= hardMax) {
            val k = buf.substring(0, hardMax).lastIndexOf(' ')
            return if (k > tiny) k + 1 else hardMax
        }
        return null
    }

    companion object {
        /** The longest sentence the streaming splitter lets through without a mark (about 30 s of speech). */
        const val MAX_TTS_CHARS = 150

        /**
         * One TTS request's text (about 2 minutes of speech, well inside the models' limits). Large on purpose:
         * TTS quotas count requests (the free tier: 10 a day), so a long reply should be a few, not dozens.
         */
        const val TTS_REQUEST_CHARS = 600

        /** Two pieces of a reply as one text: a space between Latin ones, none between Chinese. */
        fun join(a: String, b: String) =
            if (a.isEmpty()) b else if (a.last().code < 0x2E80 && b.first().code < 0x2E80) "$a $b" else a + b

        /** A whole text in TTS request-sized pieces: its sentences, packed together up to max characters each. */
        fun chunks(text: String, max: Int = TTS_REQUEST_CHARS): List<String> {
            val sp = SentenceSplitter(firstMin = Int.MAX_VALUE, longAt = max, hardMax = max)
            val sentences = sp.feed(text) + listOfNotNull(sp.flush())
            val out = ArrayList<String>()
            val cur = StringBuilder()
            for (s in sentences) {
                if (cur.isNotEmpty() && cur.length + 1 + s.length > max) {
                    out.add(cur.toString())
                    cur.setLength(0)
                }
                val j = join(cur.toString(), s)
                cur.setLength(0)
                cur.append(j)
            }
            if (cur.isNotEmpty()) out.add(cur.toString())
            return out
        }
    }
}
