package com.hwgadget.debug

/**
 * Character error rate, the usual score for Chinese ASR: (substitutions + deletions + insertions) / reference
 * length, after dropping punctuation and spaces and folding case. Latin text counts letters too (no word split), so
 * mixed Chinese/English compares on one scale. Pure Kotlin (tools/DspCli.kt tests it on a PC).
 */
object Cer {
    fun normalize(s: String): String =
        s.lowercase().filter { it.isLetterOrDigit() }

    /** (CER 0..1+, edits, reference length). An empty reference: 0 if the hypothesis is empty too, else 1. */
    fun score(reference: String, hypothesis: String): Triple<Double, Int, Int> {
        val r = normalize(reference)
        val h = normalize(hypothesis)
        if (r.isEmpty()) return Triple(if (h.isEmpty()) 0.0 else 1.0, h.length, 0)
        var prev = IntArray(h.length + 1) { it }
        var cur = IntArray(h.length + 1)
        for (i in 1..r.length) {
            cur[0] = i
            for (j in 1..h.length) {
                val sub = prev[j - 1] + if (r[i - 1] == h[j - 1]) 0 else 1
                cur[j] = minOf(sub, prev[j] + 1, cur[j - 1] + 1)
            }
            val t = prev; prev = cur; cur = t
        }
        val edits = prev[h.length]
        return Triple(edits.toDouble() / r.length, edits, r.length)
    }
}
