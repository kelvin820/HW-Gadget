package com.hwgadget.debug

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** One ASR run in the comparison. */
private class AsrRow(val model: String, val processed: Boolean) {
    var text by mutableStateOf<String?>(null)
    var ms by mutableStateOf(0L)
    var error by mutableStateOf<String?>(null)
}

/** One preset in the whisper comparison: a chain (null = the raw take), its transcript and CER. */
private class PresetRow(val name: String, val chain: DspSettings?) {
    var text by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    var cer by mutableStateOf<Double?>(null)
}

/** Whisper presets: gain only, gain plus NS or presence, and formants moved down by 5/10/15%. */
private fun whisperPresets(): List<Pair<String, DspSettings?>> {
    val agc = DspSettings(hpf = true, ns = false, shift = false, presence = false, agc = true, limiter = true)
    return listOf(
        "原始" to null,
        "AGC" to agc,
        "AGC + 降噪" to agc.copy(ns = true, nsDb = 9),
        "AGC + 齿音增强" to agc.copy(presence = true, presenceDb = 6),
        "下移 5% + AGC" to agc.copy(shift = true, shiftPct = 5),
        "下移 10% + AGC" to agc.copy(shift = true, shiftPct = 10),
        "下移 15% + AGC" to agc.copy(shift = true, shiftPct = 15),
        "浊化 + AGC" to agc.copy(voice = true, voiceF0 = Hub.dsp.voiceF0),
        "浊化 + 下移 10% + AGC" to agc.copy(voice = true, voiceF0 = Hub.dsp.voiceF0, shift = true, shiftPct = 10),
    )
}

/** Traditional characters folded to simplified, so a reference and a transcript in different scripts still match. */
private val toSimplified by lazy {
    runCatching { android.icu.text.Transliterator.getInstance("Traditional-Simplified") }.getOrNull()
}

private fun simp(s: String) = toSimplified?.transliterate(s) ?: s

/** CER with both sides in simplified characters. */
private fun cer(ref: String, hyp: String) = Cer.score(simp(ref), simp(hyp))

/** One setup in the batch: a chain (null = raw) and the whisper hint off/on (null = as the pipeline says). */
private class BatchRow(val name: String, val chain: DspSettings?, val hint: Boolean?) {
    var done by mutableStateOf(0)
    var failed by mutableStateOf(0)
    var edits by mutableStateOf(0)
    var chars by mutableStateOf(0)
    var wEdits by mutableStateOf(0)
    var wChars by mutableStateOf(0)
    var nEdits by mutableStateOf(0)
    var nChars by mutableStateOf(0)
    val cer get() = if (chars == 0) null else edits.toDouble() / chars
}

private fun pct(e: Int, n: Int) = if (n == 0) "—" else "%.1f%%".format(e * 100.0 / n)

/** The reference text of a take, kept next to it. */
private fun refFile(r: Recording) = File(r.file.parentFile, r.file.nameWithoutExtension + ".ref.txt")

/** The recordings: look (wave or spectrum), listen (raw or processed), compare ASR models, tune the chain. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LabScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = UiState.recVersion
    val recs = remember(version) { Hub.recordings.toList() }
    var sel by remember { mutableStateOf(recs.firstOrNull()) }
    var processed by remember { mutableStateOf(false) }
    var spectrum by remember { mutableStateOf(true) }
    var dsp by remember { mutableStateOf(Hub.dsp) }
    var bands by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf<Pair<ShortArray, Array<FloatArray>?>?>(null) }
    var confirmDelete by remember { mutableStateOf<Recording?>(null) }
    // Multi-select: a long press starts it, taps add or remove, then delete them together.
    val picked = remember { mutableStateListOf<String>() }   // file paths
    var confirmMany by remember { mutableStateOf(false) }
    val selecting = picked.isNotEmpty()
    val rows = remember { mutableStateListOf<AsrRow>() }
    val presetRows = remember { mutableStateListOf<PresetRow>() }
    var whisperNote by remember { mutableStateOf("") }

    // The selected take, as it should show: raw or through the chain; wave or spectrum.
    LaunchedEffect(sel, processed, spectrum, dsp) {
        val r = sel ?: run { shown = null; return@LaunchedEffect }
        bands = "…"
        val res = withContext(Dispatchers.Default) {
            var pcm = r.pcm()
            if (processed) pcm = Dsp.Chain(r.rate, dsp).processAll(pcm)
            Triple(pcm, if (spectrum) Dsp.spectrogram(pcm, r.rate, 1200) else null, Dsp.bandReport(pcm, r.rate))
        }
        shown = res.first to res.second
        bands = res.third
        whisperNote = withContext(Dispatchers.Default) {
            val (share, frames) = Dsp.voicedShare(r.pcm(), r.rate)
            if (frames < 20) "说话太短，判断不了" else
                (if (share < 0.25) "气音" else "正常发声") + "（有音高的帧 %.0f%%）".format(share * 100)
        }
    }

    fun current(r: Recording): ShortArray {
        val raw = r.pcm()
        return if (processed) Dsp.Chain(r.rate, dsp).processAll(raw) else raw
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
        item { Text("实验", style = MaterialTheme.typography.headlineSmall) }

        item {
            val r = sel
            Section(if (r == null) "还没有录音" else r.file.nameWithoutExtension) {
                if (r == null) {
                    Text("在「对话」按住说话，或用盒子录一段。")
                    return@Section
                }
                Text("%.2f s · %s · 增益 %d · 峰值 %.1f dBFS".format(r.seconds, r.format, r.micGain, r.peakDb),
                    style = MaterialTheme.typography.bodySmall)
                AndroidView({ WaveView(it) }, Modifier.fillMaxWidth().height(160.dp), update = { v ->
                    val s = shown
                    when {
                        s == null -> v.setSamples(ShortArray(0))
                        s.second != null -> v.setSpectrogram(s.second!!, r.rate)
                        else -> v.setSamples(s.first)
                    }
                })
                Text("各频段能量：$bands", style = MaterialTheme.typography.bodySmall)
                Text("判断：$whisperNote", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ processed = !processed }) { Text(if (processed) "听：处理后" else "听：原始") }
                    OutlinedButton({ spectrum = !spectrum }) { Text(if (spectrum) "看：频谱" else "看：波形") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({
                        scope.launch {
                            val pcm = withContext(Dispatchers.Default) { current(r) }
                            Talk.play(pcm, r.rate, Hub.monitor.outputLabel ?: Ai.config.output)
                        }
                    }) { Text("播放") }
                    OutlinedButton({ Talk.stopPlayback() }) { Text("停止") }
                    OutlinedButton({
                        scope.launch {
                            val f = withContext(Dispatchers.Default) {
                                if (!processed) r.file else File(ctx.cacheDir, r.file.nameWithoutExtension + "_proc.wav")
                                    .also { Wav.write(it, current(r), r.rate) }
                            }
                            exportToDownloads(ctx, f)
                        }
                    }) { Text("导出") }
                }
                TextButton({ confirmDelete = r }) { Text("删除这段", color = MaterialTheme.colorScheme.error) }
            }
        }

        item {
            Section("同一段跑多个 ASR") {
                var models by remember { mutableStateOf(Ai.config.compareModels) }
                OutlinedTextField(models, {
                    models = it
                    Ai.config = Ai.config.copy(compareModels = it)
                }, Modifier.fillMaxWidth(), label = { Text("另外比较的模型（逗号分隔）") }, singleLine = true)
                Text("会用目前的 ASR 模型加上这些模型，原始和处理后各跑一次。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button({
                    val r = sel ?: return@Button
                    val c = Ai.config
                    val names = (listOf(c.asrModel) + c.compareModels.split(",").map { it.trim() })
                        .filter { it.isNotEmpty() }.distinct()
                    rows.clear()
                    for (m in names) {
                        rows.add(AsrRow(m, false))
                        if (dsp.anyOn) rows.add(AsrRow(m, true))
                    }
                    val chain = dsp
                    for (row in rows.toList()) scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                var pcm = r.pcm()
                                if (row.processed) pcm = Dsp.Chain(r.rate, chain).processAll(pcm)
                                val t0 = System.nanoTime()
                                val text = Ai.asr(c).transcribe(pcm, r.rate, row.model, c.asrPrompt)
                                text to (System.nanoTime() - t0) / 1_000_000
                            }
                        }
                        res.onSuccess { row.text = it.first; row.ms = it.second }
                            .onFailure { row.error = it.message }
                    }
                }, enabled = sel != null) { Text("开始对比") }
                for (row in rows) {
                    HorizontalDivider()
                    Column {
                        Text("${row.model} · ${if (row.processed) "处理后" else "原始"}" +
                            (if (row.ms > 0) " · ${ms(row.ms)}" else ""), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary)
                        Text(row.error ?: row.text ?: "识别中…",
                            color = if (row.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }

        item {
            Section("气音方案对比（用 CER 打分）") {
                val r = sel
                var ref by remember(r) { mutableStateOf(r?.let { refFile(it).takeIf { f -> f.exists() }?.readText() } ?: "") }
                OutlinedTextField(ref, {
                    ref = it
                    r?.let { rr -> runCatching { refFile(rr).writeText(it) } }
                }, Modifier.fillMaxWidth(), label = { Text("这段实际说的话（标准答案）") }, minLines = 1, maxLines = 4)
                Text("用目前的 ASR 模型（${Ai.config.asrModel}）把这段分别经过 ${whisperPresets().size} 种处理后识别，" +
                    "跟标准答案比字错率 CER（越低越好）。标点和空格不算。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button({
                    val rr = r ?: return@Button
                    val c = Ai.config
                    val answer = ref
                    presetRows.clear()
                    for ((n, ch) in whisperPresets()) presetRows.add(PresetRow(n, ch))
                    for (row in presetRows.toList()) scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                var pcm = rr.pcm()
                                val prompt = Ai.asrPrompt(c, pcm, rr.rate)
                                row.chain?.let { pcm = Dsp.Chain(rr.rate, it).processAll(pcm) }
                                Ai.asr(c).transcribe(pcm, rr.rate, c.asrModel, prompt)
                            }
                        }
                        res.onSuccess {
                            row.text = it
                            if (answer.isNotBlank()) row.cer = cer(answer, it).first
                        }.onFailure { row.error = it.message }
                    }
                }, enabled = r != null) { Text("开始对比") }
                val best = presetRows.mapNotNull { it.cer }.minOrNull()
                for (row in presetRows) {
                    HorizontalDivider()
                    val top = best != null && row.cer == best
                    Column {
                        Text(row.name + (row.cer?.let { " · CER %.1f%%".format(it * 100) } ?: "") + (if (top) " ★ 最好" else ""),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (top) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                        Text(row.error ?: row.text ?: "识别中…",
                            color = if (row.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    }
                }
                if (presetRows.isNotEmpty() && presetRows.all { it.text != null || it.error != null }) {
                    val chosen = presetRows.firstOrNull { it.cer == best && it.chain != null }
                    if (chosen != null) OutlinedButton({
                        dsp = chosen.chain!!
                        Hub.dsp = chosen.chain
                        toast(ctx, "处理链已改成「${chosen.name}」")
                    }) { Text("把「${chosen.name}」设为处理链") }
                }
            }
        }

        item { BatchSection(recs) }

        item {
            Section("处理链（手机端，原始录音一律保留）") {
                fun upd(n: DspSettings) {
                    dsp = n
                    Hub.dsp = n
                }
                SwitchRow("高通", dsp.hpf, "去掉低频的风声和碰撞声") { upd(dsp.copy(hpf = it)) }
                if (dsp.hpf) Picker("截止频率", dsp.hpfHz, listOf(60, 80, 100, 150, 200), { "$it Hz" }) { upd(dsp.copy(hpfHz = it)) }
                SwitchRow("降噪", dsp.ns, "压低持续的背景噪声；气音可能被误伤") { upd(dsp.copy(ns = it)) }
                if (dsp.ns) Picker("最多降", dsp.nsDb, listOf(6, 9, 12, 18), { "$it dB" }) { upd(dsp.copy(nsDb = it)) }
                SwitchRow("浊化（LPC）", dsp.voice, "把气音的母音换成有音高的声音（像机器人，单一音高，声调仍然没有）") {
                    upd(dsp.copy(voice = it))
                }
                if (dsp.voice) Picker("音高", dsp.voiceF0, listOf(110, 140, 180, 220), { "$it Hz" }) { upd(dsp.copy(voiceF0 = it)) }
                SwitchRow("共振峰下移", dsp.shift, "把频谱往低频压：气音的共振峰比正常说话高，下移后较像 ASR 训练时听过的声音") {
                    upd(dsp.copy(shift = it))
                }
                if (dsp.shift) Picker("下移", dsp.shiftPct, listOf(5, 10, 15, 20), { "$it%" }) { upd(dsp.copy(shiftPct = it)) }
                SwitchRow("齿音增强", dsp.presence, "3 kHz 以上调大：s、sh、f 和气音") { upd(dsp.copy(presence = it)) }
                if (dsp.presence) Picker("增加", dsp.presenceDb, listOf(3, 6, 9, 12), { "+$it dB" }) { upd(dsp.copy(presenceDb = it)) }
                SwitchRow("AGC", dsp.agc, "把说话音量拉到固定大小") { upd(dsp.copy(agc = it)) }
                if (dsp.agc) Picker("目标", dsp.agcTargetDb, listOf(-26, -23, -20, -16), { "$it dBFS" }) { upd(dsp.copy(agcTargetDb = it)) }
                SwitchRow("限幅", dsp.limiter, "峰值不超过 -1 dBFS") { upd(dsp.copy(limiter = it)) }
            }
        }

        item {
            if (!selecting) {
                Text("全部录音（${recs.size}）· 长按可多选删除", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
            } else Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("已选 ${picked.size} 个", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                TextButton({
                    if (picked.size == recs.size) picked.clear()
                    else { picked.clear(); picked.addAll(recs.map { it.file.path }) }
                }) { Text(if (picked.size == recs.size) "全不选" else "全选") }
                TextButton({ confirmMany = true }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                TextButton({ picked.clear() }) { Text("取消") }
            }
        }
        items(recs, key = { it.file.path }) { r ->
            val path = r.file.path
            val on = path in picked
            fun toggle() { if (on) picked.remove(path) else picked.add(path) }
            Row(Modifier.fillMaxWidth()
                .combinedClickable(onClick = { if (selecting) toggle() else sel = r }, onLongClick = { toggle() })
                .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (selecting) Checkbox(on, { toggle() })
                Column(Modifier.weight(1f)) {
                    Text(r.file.nameWithoutExtension, style = MaterialTheme.typography.bodyMedium,
                        color = if (r === sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    Text("%.1f s · %s%s".format(r.seconds, r.format, if (r.offline) " · 离线" else ""),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider()
        }
    }

    if (confirmMany) {
        val doomed = recs.filter { it.file.path in picked }
        AlertDialog(onDismissRequest = { confirmMany = false }, title = { Text("删除 ${doomed.size} 段录音？") },
            text = { Text("选中的录音会从手机上删除，无法复原。对话里用到它们的那几轮就不能再播原音。") },
            confirmButton = { TextButton({
                for (r in doomed) {
                    Hub.delete(r)
                    if (sel === r) sel = null
                }
                picked.clear()
                confirmMany = false
            }) { Text("删除 ${doomed.size} 段") } },
            dismissButton = { TextButton({ confirmMany = false }) { Text("取消") } })
    }

    confirmDelete?.let { r ->
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("删除这段录音？") },
            text = { Text("${r.file.name} 会从手机上删除，无法复原。") },
            confirmButton = { TextButton({
                Hub.delete(r)
                if (sel === r) sel = null
                confirmDelete = null
            }) { Text("删除") } },
            dismissButton = { TextButton({ confirmDelete = null }) { Text("取消") } })
    }
}

/**
 * Every take with a reference text, through each chosen setup, scored together: CER as total edits over total
 * reference characters, overall and split by whispered / voiced takes. At most 4 ASR requests at a time.
 */
@Composable
private fun BatchSection(recs: List<Recording>) {
    val scope = rememberCoroutineScope()
    val presets = remember { whisperPresets() }
    val picked = remember { mutableStateListOf("原始", "浊化 + AGC", "下移 10% + AGC") }
    var bothHints by remember { mutableStateOf(true) }
    val rows = remember { mutableStateListOf<BatchRow>() }
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var status by remember { mutableStateOf("") }
    val withRef = recs.filter { refFile(it).let { f -> f.exists() && f.readText().isNotBlank() } }

    Section("批次评测（平均 CER）") {
        Text("有标准答案的录音：${withRef.size} 段。在上面「气音方案对比」填好每段的标准答案，这里一次全部跑完。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((n, _) in presets) Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(n in picked, { if (it) picked.add(n) else picked.remove(n) })
            Text(n)
        }
        SwitchRow("气音提示有／没有各跑一次", bothHints, "关掉则照「管线」页的气音提示设定") { bothHints = it }
        val setups = presets.filter { it.first in picked }.size * (if (bothHints) 2 else 1)
        Text("共 ${withRef.size * setups} 次 ASR 请求（${Ai.config.asrModel}）", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                val c = Ai.config
                rows.clear()
                for ((n, ch) in presets.filter { it.first in picked }) {
                    if (bothHints) {
                        rows.add(BatchRow("$n · 无提示", ch, false))
                        rows.add(BatchRow("$n · 气音提示", ch, true))
                    } else rows.add(BatchRow(n, ch, null))
                }
                val gate = kotlinx.coroutines.sync.Semaphore(4)
                val takes = withRef.toList()
                status = "跑中…"
                job = scope.launch {
                    val all = ArrayList<kotlinx.coroutines.Job>()
                    for (r in takes) {
                        val ref = refFile(r).readText()
                        val raw = withContext(Dispatchers.Default) { r.pcm() }
                        val whisper = withContext(Dispatchers.Default) { Ai.isWhisper(raw, r.rate) }
                        for (row in rows.toList()) all.add(launch {
                            gate.acquire()
                            try {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val prompt = when (row.hint) {
                                            true -> c.asrPrompt + "\n" + c.whisperHint
                                            false -> c.asrPrompt
                                            null -> Ai.asrPrompt(c, raw, r.rate)
                                        }
                                        val pcm = row.chain?.let { Dsp.Chain(r.rate, it).processAll(raw) } ?: raw
                                        Ai.asr(c).transcribe(pcm, r.rate, c.asrModel, prompt)
                                    }
                                }
                                res.onSuccess { hyp ->
                                    val (_, e, n) = cer(ref, hyp)
                                    row.edits += e; row.chars += n
                                    if (whisper == true) { row.wEdits += e; row.wChars += n }
                                    if (whisper == false) { row.nEdits += e; row.nChars += n }
                                    row.done++
                                }.onFailure { row.failed++ }
                            } finally {
                                gate.release()
                            }
                        })
                    }
                    all.forEach { it.join() }
                    status = "完成"
                }
            }, enabled = withRef.isNotEmpty() && picked.isNotEmpty() && job?.isActive != true) { Text("开始批次评测") }
            if (job?.isActive == true) OutlinedButton({ job?.cancel(); status = "已停止" }) { Text("停止") }
        }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
        val best = rows.mapNotNull { it.cer }.minOrNull()
        for (row in rows) {
            HorizontalDivider()
            val top = best != null && row.cer == best
            Column {
                Text(row.name + (if (top) " ★ 最好" else ""), style = MaterialTheme.typography.labelMedium,
                    color = if (top) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                Text("CER 全部 ${pct(row.edits, row.chars)} · 气音 ${pct(row.wEdits, row.wChars)} · " +
                    "正常 ${pct(row.nEdits, row.nChars)} · ${row.done}/${withRef.size}" +
                    (if (row.failed > 0) " · 失败 ${row.failed}" else ""))
            }
        }
    }
}
