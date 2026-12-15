package com.hwgadget.debug

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The whisper test corpus and where its takes go. A scene is device x environment x noise level; each scene holds at
 * most one take per sentence, in files/corpus/<scene>/: <id>.wav, <id>.ref.txt (the sentence) and <id>.json (what
 * was recorded how), plus index.tsv. The take also stays in the recordings with its .ref.txt, so the lab's batch
 * CER runs on it as it is.
 * Pull everything with: adb exec-out run-as com.hwgadget.debug tar c files/corpus > corpus.tar
 */
object Corpus {
    class Item(val id: String, val text: String, val note: String = "")

    /** "bg": three seconds of no speech, the scene's floor (silence or the noise alone); no reference text. */
    val items: List<Item> = listOf(
        Item("bg", "", "不说话，录 3 秒环境声"),
        // 2026-12-09's seven, kept so the old numbers stay comparable
        Item("s01", "妈妈骑马，马慢，妈妈骂马。"),
        Item("s02", "请问是十四号还是四十号？"),
        Item("s03", "四十四只石狮子是死的。"),
        Item("s04", "明天早上七点四十五分，在三号门集合。"),
        Item("s05", "下周我们去鄂尔多斯参加锂电池研讨会。"),
        Item("s06", "音量调小一点。"),
        Item("s07", "今天下午三点的会议改到明天上午十点，地点还是在二楼的小会议室，请大家准时参加。"),
        // s / sh / c / ch / z / zh, which ride on the high band
        Item("s08", "是三十三还是十三，你再说一遍。"),
        Item("s09", "苏州和徐州不是同一个地方。"),
        Item("s10", "这个山上的松树长得又细又长。"),
        Item("s11", "森林里住着三只小松鼠和四只小刺猬。"),
        Item("s12", "他说这次的诗词比赛在实验室旁边的报告厅举行。"),
        Item("s13", "周日中午和陈晨在新世界百货吃寿司。"),
        // numbers
        Item("s14", "上周四的账单一共是两千三百四十八块。"),
        Item("s15", "我的验证码是七九二零五一。"),
        Item("s16", "明年三月十四日是星期六吗？"),
        Item("s17", "请把空调温度调到二十六度。"),
        Item("s18", "把闹钟设在早上六点半。"),
        // names and places
        Item("s19", "打电话给张三丰。"),
        Item("s20", "发消息给李思思，说我晚十分钟到。"),
        Item("s21", "帮我订明天下午四点去上海的高铁票。"),
        Item("s22", "今天深圳会不会下雨？"),
        Item("s23", "帮我查一下 iPhone 和 Pixel 哪个续航更好。"),
        // short commands
        Item("s24", "下一首歌。"),
        Item("s25", "暂停。"),
        Item("s26", "导航到最近的加油站。"),
        Item("s27", "把这张照片分享给妈妈。"),
        // longer
        Item("s28", "提醒我下班前把报告发给王经理。"),
        Item("s29", "从这里到机场大概要多少时间？"),
        Item("s30", "刚才那句话请翻译成英文。"),
    )

    val devices = listOf("box" to "盒子", "headset" to "蓝牙耳机", "phone" to "手机")
    /** "normal": the same sentences spoken in a normal voice, in quiet: paired data and the voice prompt for whisper-to-voiced. */
    val envs = listOf("quiet" to "安静", "normal" to "正常说话(安静)", "office" to "办公室", "cafe" to "咖啡厅", "street" to "街道", "fan" to "风扇/空调")
    val levels = listOf("low" to "噪音小", "high" to "噪音大")

    fun scene(device: String, env: String, level: String) = if (env == "quiet" || env == "normal") "${device}_$env" else "${device}_${env}_$level"

    fun dir(ctx: Context, scene: String) = File(ctx.filesDir, "corpus/$scene")

    fun has(ctx: Context, scene: String, id: String) = File(dir(ctx, scene), "$id.wav").exists()

    /** The recording a scene's take came from (to delete it with the take), if it's still there. */
    fun source(ctx: Context, scene: String, id: String): String? = runCatching {
        JSONObject(File(dir(ctx, scene), "$id.json").readText()).optString("source").ifEmpty { null }
    }.getOrNull()

    /** Files a take into its scene (replacing one there) and puts the reference next to the recording too. */
    fun save(ctx: Context, scene: String, item: Item, r: Recording, note: String) {
        val d = dir(ctx, scene).apply { mkdirs() }
        r.file.copyTo(File(d, "${item.id}.wav"), overwrite = true)
        val ref = File(d, "${item.id}.ref.txt")
        if (item.text.isNotEmpty()) {
            ref.writeText(item.text)
            File(r.file.parentFile, r.file.nameWithoutExtension + ".ref.txt").writeText(item.text)
        } else ref.delete()
        val j = JSONObject().put("scene", scene).put("id", item.id).put("text", item.text)
            .put("source", r.file.path).put("format", r.format).put("rate", r.rate)
            .put("seconds", r.seconds).put("peak_db", r.peakDb).put("mic_gain", r.micGain)
            .put("note", note).put("time", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        File(d, "${item.id}.json").writeText(j.toString(1))
        writeIndex(ctx, scene)
    }

    fun remove(ctx: Context, scene: String, id: String) {
        val d = dir(ctx, scene)
        for (ext in listOf("wav", "ref.txt", "json")) File(d, "$id.$ext").delete()
        writeIndex(ctx, scene)
    }

    private fun writeIndex(ctx: Context, scene: String) {
        val d = dir(ctx, scene)
        val sb = StringBuilder("id\tseconds\tpeak_db\tformat\tnote\ttext\n")
        for (it in items) {
            val j = runCatching { JSONObject(File(d, "${it.id}.json").readText()) }.getOrNull() ?: continue
            sb.append(it.id).append('\t').append("%.2f".format(j.optDouble("seconds"))).append('\t')
                .append("%.1f".format(j.optDouble("peak_db"))).append('\t').append(j.optString("format")).append('\t')
                .append(j.optString("note")).append('\t').append(it.text).append('\n')
        }
        File(d, "index.tsv").writeText(sb.toString())
    }
}

/**
 * Records the corpus one sentence at a time: pick the scene, the sentence shows big, record it (the box's button,
 * or hold the button here for the phone's or the headset's mic), it plays back, then redo or go on. The AI
 * conversation is off while this tab is open, so takes only get recorded.
 */
@Composable
fun RecordScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("hwgadget", Context.MODE_PRIVATE) }
    var device by remember { mutableStateOf(prefs.getString("corpus_device", "box") ?: "box") }
    var env by remember { mutableStateOf(prefs.getString("corpus_env", "quiet") ?: "quiet") }
    var level by remember { mutableStateOf(prefs.getString("corpus_level", "low") ?: "low") }
    var note by remember { mutableStateOf(prefs.getString("corpus_note", "") ?: "") }
    var headsetName by remember { mutableStateOf(prefs.getString("corpus_headset", "") ?: "") }
    var autoPlay by remember { mutableStateOf(prefs.getBoolean("corpus_autoplay", true)) }
    val scene = Corpus.scene(device, env, level)
    var cur by remember { mutableIntStateOf(0) }
    var version by remember { mutableIntStateOf(0) }   // bumped when a scene's takes change
    var last by remember { mutableStateOf<Recording?>(null) }   // the take just recorded for cur
    var status by remember { mutableStateOf("") }
    val player = remember { Player(ctx) }
    val list = rememberLazyListState()

    // No AI calls on these takes; the conversation's own setting comes back when the tab closes.
    DisposableEffect(Unit) {
        val was = Talk.auto
        Talk.auto = false
        onDispose {
            Talk.auto = was
            player.stop()
        }
    }

    // A scene opens at its first sentence without a take.
    LaunchedEffect(scene) {
        prefs.edit().putString("corpus_device", device).putString("corpus_env", env).putString("corpus_level", level).apply()
        cur = Corpus.items.indexOfFirst { !Corpus.has(ctx, scene, it.id) }.let { if (it < 0) 0 else it }
        last = null
        status = ""
    }
    LaunchedEffect(cur) { list.animateScrollToItem(maxOf(0, cur - 2)) }

    fun take(r: Recording) {
        val item = Corpus.items[cur]
        scope.launch {
            withContext(Dispatchers.IO) {
                // A redo: the take it replaces leaves the recordings too.
                Corpus.source(ctx, scene, item.id)?.let { old ->
                    if (old != r.file.path) Hub.recordings.firstOrNull { it.file.path == old }?.let { Hub.delete(it) }
                }
                Corpus.save(ctx, scene, item, r, note)
            }
            last = r
            version++
            val warn = buildList {
                if (r.peakDb > -1.0) add("削波了（峰值 %.1f dBFS），调小增益再录".format(r.peakDb))
                if (item.text.isNotEmpty() && r.seconds < 0.8) add("太短（%.2f 秒），可能没录完整".format(r.seconds))
                if (r.peakDb < -50) add("很小声（峰值 %.1f dBFS）".format(r.peakDb))
            }
            status = "已录 %.2f 秒，峰值 %.1f dBFS".format(r.seconds, r.peakDb) +
                if (warn.isEmpty()) "" else "\n⚠ " + warn.joinToString("；")
            if (autoPlay) {
                val pcm = withContext(Dispatchers.Default) { r.pcm() }
                player.play(pcm, r.rate, null)
                // A finished track left open keeps media "playing": the phone then starts A2DP to the headset with
                // the next call link, which some headsets (the Skyted) answer by dropping the call link.
                delay(pcm.size * 1000L / r.rate + 300)
                if (last == r) player.stop()
            }
        }
    }

    // The box's takes: each new push-to-talk recording while this tab is open belongs to the current sentence.
    val seen = remember { HashSet(Hub.recordings.map { it.file.path }) }
    val recVersion = UiState.recVersion
    LaunchedEffect(recVersion) {
        val newest = Hub.recordings.firstOrNull() ?: return@LaunchedEffect
        if (!seen.add(newest.file.path)) return@LaunchedEffect
        if (device == "box" && newest.file.name.startsWith("ptt_")) take(newest)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        // ---- the scene ----
        ChipRow("设备", Corpus.devices, device) { device = it }
        ChipRow("环境", Corpus.envs, env) { env = it }
        if (env != "quiet" && env != "normal") ChipRow("噪音", Corpus.levels, level) { level = it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(note, {
                note = it
                prefs.edit().putString("corpus_note", it).apply()
            }, Modifier.weight(1f), singleLine = true, label = { Text("备注（增益、AFE、距离…，存进每一段）") })
        }
        val done = remember(scene, version) { Corpus.items.count { Corpus.has(ctx, scene, it.id) } }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
            Text("场景 $scene · 已录 $done / ${Corpus.items.size}", Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall)
            Text("自动回放", style = MaterialTheme.typography.bodySmall)
            Switch(autoPlay, {
                autoPlay = it
                prefs.edit().putBoolean("corpus_autoplay", it).apply()
            }, Modifier.padding(start = 4.dp))
        }

        // ---- the sentence to say ----
        val item = Corpus.items[cur]
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Column(Modifier.padding(14.dp)) {
                Text("${item.id} · ${cur + 1} / ${Corpus.items.size}", style = MaterialTheme.typography.labelSmall)
                Text(item.text.ifEmpty { item.note }, fontSize = 24.sp, lineHeight = 32.sp,
                    color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(when (device) {
                    "box" -> if (UiState.capturing) "录音中…放开盒子按钮结束" else "按住盒子按钮，用气音说这句"
                    else -> "按住下面的按钮，用气音说这句"
                }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall,
                    color = if (status.contains("⚠")) Color(0xFFC0392B) else MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
        if (device == "headset") HeadsetPicker(headsetName) {
            headsetName = it
            prefs.edit().putString("corpus_headset", it).apply()
        }
        if (device != "box") HoldToRecord(device == "headset", headsetName, beforeStart = { player.stop() },
            dropped = { s -> status = "⚠ $s" }) { r -> take(r) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            OutlinedButton({ if (cur > 0) { cur--; last = null; status = "" } }) { Text("上一句") }
            OutlinedButton({
                val f = File(Corpus.dir(ctx, scene), "${item.id}.wav")
                if (f.exists()) scope.launch {
                    val pcm = withContext(Dispatchers.IO) { Wav.read(f) }
                    player.play(pcm, Wav.rate(f), null)
                } else toast(ctx, "这句还没录")
            }) { Text("回放") }
            OutlinedButton({
                Corpus.source(ctx, scene, item.id)?.let { p -> Hub.recordings.firstOrNull { it.file.path == p }?.let { Hub.delete(it) } }
                Corpus.remove(ctx, scene, item.id)
                version++
                last = null
                status = "已删除，再录一次"
            }, enabled = remember(scene, version, cur) { Corpus.has(ctx, scene, item.id) }) { Text("重录") }
            Button({
                player.stop()
                val next = (cur + 1 until Corpus.items.size).firstOrNull { !Corpus.has(ctx, scene, Corpus.items[it].id) }
                    ?: (cur + 1).coerceAtMost(Corpus.items.size - 1)
                cur = next
                last = null
                status = ""
            }) { Text("下一句") }
        }
        HorizontalDivider()

        // ---- every sentence: tap one to record it ----
        LazyColumn(state = list, modifier = Modifier.fillMaxWidth().weight(1f)) {
            itemsIndexed(Corpus.items) { i, it ->
                val has = remember(scene, version) { Corpus.has(ctx, scene, it.id) }
                Row(Modifier.fillMaxWidth()
                    .background(if (i == cur) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable { cur = i; last = null; status = "" }
                    .padding(vertical = 8.dp, horizontal = 4.dp)) {
                    Text(if (has) "✓" else "·", Modifier.padding(end = 8.dp),
                        color = if (has) Color(0xFF2E9E5B) else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(it.id, Modifier.padding(end = 8.dp), style = MaterialTheme.typography.labelSmall)
                    Text(it.text.ifEmpty { it.note }, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Text("导出：adb exec-out run-as com.hwgadget.debug tar c files/corpus > corpus.tar",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp))
    }
}

@Composable
private fun ChipRow(label: String, options: List<Pair<String, String>>, sel: String, pick: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.horizontalScroll(rememberScrollState())) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        for ((k, name) in options) FilterChip(sel == k, { pick(k) }, label = { Text(name) })
    }
}

/** Hold to record with the phone's mic, or the Bluetooth headset's (its call link comes up first: yellow). */
@Composable
private fun HoldToRecord(headset: Boolean, headsetName: String, beforeStart: () -> Unit, dropped: (String) -> Unit,
                         done: (Recording) -> Unit) {
    val ctx = LocalContext.current
    val mic = remember { PhoneMic(ctx) }
    var holding by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var level by remember { mutableDoubleStateOf(-90.0) }
    var dev by remember { mutableStateOf<android.media.AudioDeviceInfo?>(null) }
    var lost by remember { mutableStateOf(false) }
    LaunchedEffect(holding) {
        while (holding) {
            level = mic.levelDb
            ready = mic.ready
            dev?.let { d -> if (ready && !mic.linkedTo(d)) lost = true }
            mic.error?.let { toast(ctx, it); holding = false }
            delay(80)
        }
        ready = false
    }
    val connecting = holding && !ready
    Surface(shape = RoundedCornerShape(24.dp), color = when {
        connecting -> Color(0xFFF2B33D)
        holding -> Color(0xFF2E9E5B)
        else -> MaterialTheme.colorScheme.secondaryContainer
    }, modifier = Modifier.fillMaxWidth().height(56.dp).padding(vertical = 2.dp).pointerInput(headset) {
        detectTapGestures(onPress = {
            if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                toast(ctx, "需要麦克风权限")
                return@detectTapGestures
            }
            val link = Hub.headsetLink
            val pick = if (!headset) null else mic.headsets().let { all ->
                all.firstOrNull { headsetLabel(it) == headsetName } ?: all.firstOrNull()
            }
            val useHeadset = pick != null
            if (headset && !useHeadset) {
                toast(ctx, "没有连着带麦克风的蓝牙耳机")
                return@detectTapGestures
            }
            beforeStart()
            dev = pick
            lost = false
            val monitor = Hub.monitorTake(mic.rate, useHeadset, null)
            mic.onPcm = { pcm, n -> monitor(pcm, n) }
            if (!mic.start(useHeadset, link, false, Hub.phoneMicGainDb, Hub.phoneMicCallFx, pick)) {
                Hub.monitorTakeEnd()
                toast(ctx, "麦克风打不开")
                return@detectTapGestures
            }
            holding = true
            val t0 = System.nanoTime()
            tryAwaitRelease()
            holding = false
            val wasLost = lost || (pick != null && ready && !mic.linkedTo(pick))
            val pcm = mic.stop()
            Hub.monitorTakeEnd()
            dev = null
            if (wasLost) {
                dropped("耳机中途断线（通话声道被耳机关掉），这句没存，请重录")
                return@detectTapGestures
            }
            if (pcm.size < mic.rate * 3 / 10) {
                toast(ctx, mic.error ?: "太短了，按住说话")
                return@detectTapGestures
            }
            val source = if (useHeadset) "headset" else "phone"
            val r = Hub.saveRecording(source, pcm, mic.rate,
                mic.formatLabel() + (pick?.let { " · " + headsetLabel(it) } ?: ""), (System.nanoTime() - t0) / 1e9, 0,
                Capture.peakDbOf(pcm), false)
            if (r != null) done(r)
        })
    }) {
        Box(contentAlignment = Alignment.Center) {
            Text(when {
                connecting -> "正在接通耳机麦克风…先别说话"
                holding -> "录音中 · 放开结束 · %.0f dBFS".format(level)
                headset -> "按住用蓝牙耳机麦克风录这句"
                else -> "按住用手机麦克风录这句"
            }, color = if (holding) Color.White else MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

private fun headsetLabel(d: android.media.AudioDeviceInfo) =
    (d.productName?.toString()?.takeIf { it.isNotBlank() } ?: "耳机") +
        if (d.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET) " (LE Audio)" else " (HFP)"

/** Which connected headset to record from (two can be connected at once: the first found isn't always the one). */
@Composable
private fun HeadsetPicker(sel: String, pick: (String) -> Unit) {
    val ctx = LocalContext.current
    val mic = remember { PhoneMic(ctx) }
    var names by remember { mutableStateOf(listOf<String>()) }
    LaunchedEffect(Unit) {
        while (true) {
            names = mic.headsets().map { headsetLabel(it) }.distinct()
            delay(3000)
        }
    }
    LaunchedEffect(names) { if (names.isNotEmpty() && sel !in names) pick(names.first()) }
    if (names.isEmpty()) Text("没有连着带麦克风的蓝牙耳机", style = MaterialTheme.typography.bodySmall,
        color = Color(0xFFC0392B))
    else ChipRow("耳机", names.map { it to it }, sel, pick)
}
