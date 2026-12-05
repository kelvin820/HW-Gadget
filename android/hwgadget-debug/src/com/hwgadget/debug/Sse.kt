package com.hwgadget.debug

import java.io.BufferedReader

/** Server-sent events: each event's data lines, joined (a blank line ends an event). */
object Sse {
    fun read(r: BufferedReader, onData: (String) -> Unit) {
        val data = StringBuilder()
        while (true) {
            val line = r.readLine()
            if (line == null || line.isEmpty()) {
                if (data.isNotEmpty()) {
                    val d = data.toString()
                    data.setLength(0)
                    if (d != "[DONE]") onData(d)
                }
                if (line == null) return
                continue
            }
            if (line.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substring(5).trimStart())
            }
        }
    }
}
