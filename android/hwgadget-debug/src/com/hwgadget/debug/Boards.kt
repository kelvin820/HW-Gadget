package com.hwgadget.debug

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONObject

/**
 * The boards this phone has used, kept across launches: each board's address (its debug image advertises from a
 * fixed random address, so it stays the same), its DBG-<tail> name, the model its Device Information reports, and
 * the nickname the user gave it. The list is Compose state, so the 设备 tab redraws when it changes.
 */
class Boards(ctx: Context) {

    data class Board(val addr: String, val name: String, val model: String = "", val nick: String = "") {
        /** "1.43C" from "Waveshare ESP32-S3-Touch-AMOLED-1.43C"; else the model as reported. */
        val shortModel: String
            get() = Regex("""AMOLED-(\S+)$""").find(model)?.groupValues?.get(1) ?: model
        val label: String get() = nick.ifEmpty { name }
    }

    private val prefs = ctx.getSharedPreferences("hwgadget", Context.MODE_PRIVATE)
    val list = mutableStateListOf<Board>()

    init {
        val o = runCatching { JSONObject(prefs.getString("boards", "{}") ?: "{}") }.getOrDefault(JSONObject())
        for (addr in o.keys()) {
            val b = o.getJSONObject(addr)
            list.add(Board(addr, b.optString("name"), b.optString("model"), b.optString("nick")))
        }
        // The board remembered before this list existed.
        val addr = prefs.getString("dev_addr", null)
        if (addr != null && list.none { it.addr == addr }) {
            list.add(Board(addr, prefs.getString("dev_name", "") ?: ""))
            save()
        }
        list.sortBy { it.label }
    }

    fun get(addr: String) = list.firstOrNull { it.addr == addr }

    /** Adds the board, or updates its name or model; the nickname stays. */
    fun remember(addr: String, name: String? = null, model: String? = null) {
        val old = get(addr)
        val b = (old ?: Board(addr, name ?: "")).let {
            it.copy(name = name?.takeIf { n -> n.isNotEmpty() } ?: it.name, model = model ?: it.model)
        }
        if (b == old) return
        put(b)
    }

    fun rename(addr: String, nick: String) {
        get(addr)?.let { put(it.copy(nick = nick.trim())) }
    }

    fun forget(addr: String) {
        list.removeAll { it.addr == addr }
        save()
    }

    private fun put(b: Board) {
        val i = list.indexOfFirst { it.addr == b.addr }
        if (i >= 0) list[i] = b else list.add(b)
        list.sortBy { it.label }
        save()
    }

    private fun save() {
        val o = JSONObject()
        for (b in list) o.put(b.addr, JSONObject().put("name", b.name).put("model", b.model).put("nick", b.nick))
        prefs.edit().putString("boards", o.toString()).apply()
    }
}
