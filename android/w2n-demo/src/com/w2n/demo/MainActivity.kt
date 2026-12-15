package com.w2n.demo

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    companion object {
        private var demo: Demo? = null
        fun demo(a: ComponentActivity) = demo ?: Demo(a.applicationContext).also { demo = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val need = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.RECORD_AUDIO).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else start()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        start()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        demo?.let { d -> intent.getStringExtra("wav")?.let { d.takeFromFile(it) } }
    }

    private fun start() {
        val d = demo(this)
        intent?.getStringExtra("wav")?.let { d.takeFromFile(it) }
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen(d) }
            }
        }
    }
}

@Composable
private fun Screen(d: Demo) {
    Box(Modifier.fillMaxSize()) {
        TakeList(d)
        if (d.recording) RecordingFrame(d)
    }
}

/**
 * As in HW-Gadget: while a take is recorded the whole screen gets a frame, red once audio really arrives
 * (with seconds and a level bar on a pill at the top), amber while the button is held but nothing comes yet.
 */
@Composable
private fun RecordingFrame(d: Demo) {
    var st by remember { mutableStateOf<Demo.InStatus?>(null) }
    LaunchedEffect(Unit) { while (true) { st = d.inputStatus(); delay(100) } }
    val s = st ?: return
    val color = if (s.receiving) Color(0xFFE53935) else Color(0xFFFFA000)
    Box(Modifier.fillMaxSize().border(5.dp, color)) {
        Row(Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.statusBars).padding(top = 4.dp)
            .background(color, RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (s.receiving) "● 收到${s.what}音訊  %.1f s".format(s.seconds) else "按著按鍵，但還沒收到音訊…",
                color = Color.White, style = MaterialTheme.typography.labelLarge)
            if (s.receiving) LinearProgressIndicator(
                progress = { ((s.db + 70.0) / 70.0).toFloat().coerceIn(0f, 1f) },   // -70 .. 0 dBFS
                modifier = Modifier.width(60.dp).height(6.dp), color = Color.White,
                trackColor = Color.White.copy(alpha = 0.3f), drawStopIndicator = {})
        }
    }
}

@Composable
private fun TakeList(d: Demo) {
    var showMore by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Spacer(Modifier.height(12.dp))
            Text("W2N Demo", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text("耳語 → 你的聲音", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text("模型：" + d.modelState, fontSize = 13.sp,
                color = if (d.modelReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        }
        item { InputCard(d) }
        item { VoiceCard(d) }
        item { OutputCard(d) }
        item { TalkArea(d) }
        if (d.takes.isNotEmpty()) item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("錄音", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = { d.clearTakes() }) { Text("清除列表") }
            }
        }
        items(d.takes, key = { it.id }) { TakeRow(d, it) }
        item {
            TextButton(onClick = { showMore = !showMore }) { Text(if (showMore) "收起設定" else "更多設定與紀錄") }
            if (showMore) MoreCard(d)
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun InputCard(d: Demo) {
    Section("輸入") {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Demo.Input.entries.forEachIndexed { i, v ->
                SegmentedButton(selected = d.input == v, onClick = { d.chooseInput(v) },
                    shape = SegmentedButtonDefaults.itemShape(i, Demo.Input.entries.size)) { Text(v.label) }
            }
        }
        when (d.input) {
            Demo.Input.BOX -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("連線盒子", fontWeight = FontWeight.Medium)
                        Text(if (d.boxLink) "關掉就放開盒子，不會再自動重連" else "目前不佔用盒子，其他 APP／測試可以連",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = d.boxLink, onCheckedChange = { d.chooseBoxLink(it) })
                }
                Text(d.boxState, fontSize = 13.sp,
                    color = if (d.boxReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                if (d.boxLink) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { d.connectBox() }) { Text("連線") }
                    OutlinedButton(onClick = { d.connectBox(rescan = true) }) { Text("重新找盒子") }
                }
            }
            Demo.Input.PHONE -> Text("手機內建麥克風（語音辨識音源，無降噪）", fontSize = 13.sp)
            Demo.Input.HEADSET -> {
                var name by remember { mutableStateOf(d.headsetLabel()) }
                LaunchedEffect(Unit) { while (true) { name = d.headsetLabel(); delay(2000) } }
                Text(name, fontSize = 13.sp)
                Text("藍牙耳機錄音時會切到通話模式（約 0.5–1 秒才開始收音），放開後回到音樂模式播放。",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun OutputCard(d: Demo) {
    Section("輸出") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("即時串流輸出", fontWeight = FontWeight.Medium)
                Text(if (d.liveMode) "按著說話時，轉換後的聲音一路從耳機出來（給聽的人戴）"
                     else "放開後才整句轉換播放", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = d.liveMode, onCheckedChange = { d.chooseLive(it) })
        }
        if (!d.liveMode) SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Demo.Output.entries.forEachIndexed { i, v ->
                SegmentedButton(selected = d.output == v, onClick = { d.chooseOutput(v) },
                    shape = SegmentedButtonDefaults.itemShape(i, Demo.Output.entries.size)) { Text(v.label) }
            }
        }
        var open by remember { mutableStateOf(false) }
        var outs by remember { mutableStateOf(d.outputs()) }
        Box {
            OutlinedButton(onClick = { outs = d.outputs(); open = true }) { Text("播放到：" + d.outDeviceLabel.replace("System default", "系統預設")) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                outs.forEach { o ->
                    DropdownMenuItem(text = { Text(o.label.replace("System default", "系統預設")) },
                        onClick = { d.chooseOutDevice(o.label); open = false })
                }
            }
        }
    }
}

/** About 35 s read aloud at a normal pace; varied sounds and tones, nothing that needs a particular accent. */
private const val ENROLL_TEXT =
    "今天早上我六點半起床，先喝了一杯溫水，再到樓下的公園走了二十分鐘。" +
    "天氣很好，風不大，路邊的花開得正漂亮。回家以後我煮了稀飯，配上一顆荷包蛋和一點青菜。" +
    "出門前我檢查了錢包、鑰匙和手機，順便把垃圾拿下去丟。" +
    "公車來得有點慢，所以我打電話跟同事說會晚五分鐘到。" +
    "下午開會的時候，我們討論了新產品的設計，還有下個月要去台中、高雄出差的行程。" +
    "晚上回到家，我想泡個熱水澡，聽一點音樂，早點休息。"

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VoiceCard(d: Demo) {
    Section("目標聲音") {
        if (!d.enrolling) {
            var open by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { open = true }, enabled = !d.recording) { Text("轉成：" + d.voiceName) }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        DropdownMenuItem(text = { Text("預設（開發者）") }, onClick = { d.chooseVoice("default"); open = false })
                        d.voiceList.forEach { v ->
                            DropdownMenuItem(text = { Text("%s（%.0f 秒）".format(v.name, v.seconds)) },
                                onClick = { d.chooseVoice(v.id); open = false })
                        }
                    }
                }
                if (d.voiceId != "default") TextButton(onClick = { d.deleteVoice(d.voiceId) }) { Text("刪除") }
            }
            if (d.canEnroll) FilledTonalButton(onClick = { d.startEnroll() }, enabled = !d.recording && d.modelReady) {
                Text("錄製新聲紋")
            } else Text("要錄聲紋，先在電腦執行 tools/push-models.ps1（含聲紋模型 spk_enc.onnx）",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            var name by remember { mutableStateOf("") }
            Text("用平常的聲音（不要耳語），按住說話鍵唸下面這段。可以分好幾次按，累積到 %.0f 秒就夠了；輸入用上面選的（盒子／手機／耳機）。"
                .format(Voices.TARGET_S), fontSize = 13.sp)
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp)) {
                Text(ENROLL_TEXT, fontSize = 17.sp, lineHeight = 28.sp, modifier = Modifier.padding(12.dp))
            }
            LinearProgressIndicator(progress = { (d.enrollSeconds / Voices.TARGET_S).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth())
            Text("已收到 %.1f 秒說話（至少 %.0f 秒，建議 %.0f 秒）".format(d.enrollSeconds, Voices.MIN_S, Voices.TARGET_S),
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // The keyboard used to cover 完成: the list shrinks above it (imePadding on TakeList), the buttons are
            // scrolled into view once the keyboard is up, and the keyboard's own ✓ key closes it.
            val focus = LocalFocusManager.current
            val buttons = remember { BringIntoViewRequester() }
            val scope = rememberCoroutineScope()
            androidx.compose.material3.OutlinedTextField(value = name, onValueChange = { name = it.take(20) },
                label = { Text("名稱（例如：小明）") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                modifier = Modifier.fillMaxWidth().onFocusChanged {
                    if (it.isFocused) scope.launch { delay(350); buttons.bringIntoView() }
                })
            Row(Modifier.bringIntoViewRequester(buttons), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { focus.clearFocus(); d.finishEnroll(name) },
                    enabled = !d.enrollBusy && !d.recording && d.enrollSeconds >= Voices.MIN_S) {
                    Text(if (d.enrollBusy) "計算中…" else "完成")
                }
                OutlinedButton(onClick = { d.undoEnrollPart() }, enabled = !d.enrollBusy && d.enrollSeconds > 0) { Text("刪掉上一段") }
                TextButton(onClick = { d.cancelEnroll() }, enabled = !d.enrollBusy) { Text("取消") }
            }
        }
    }
}

@Composable
private fun TalkArea(d: Demo) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        var secs by remember { mutableStateOf(0.0) }
        LaunchedEffect(d.recording) {
            while (d.recording) { secs = (System.nanoTime() - d.recStart) / 1e9; delay(100) }
        }
        if (d.input == Demo.Input.BOX) {
            Box(Modifier.size(150.dp).clip(CircleShape)
                .background(if (d.recording) Color(0xFFD32F2F) else MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center) {
                Text(if (d.recording) "錄音中\n%.1f s".format(secs) else "按住盒子\n的按鈕說話",
                    color = if (d.recording) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 18.sp, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        } else {
            Box(Modifier.size(150.dp).clip(CircleShape)
                .background(if (d.recording) Color(0xFFD32F2F) else MaterialTheme.colorScheme.primary)
                .pointerInput(d.input) {
                    awaitEachGesture {
                        awaitFirstDown()
                        val ok = d.micDown()
                        waitForUpOrCancellation()
                        if (ok) d.micUp()
                    }
                }, contentAlignment = Alignment.Center) {
                val wait = d.recording && !d.mic.ready && d.input == Demo.Input.HEADSET
                Text(when {
                    wait -> "耳機接通中…"
                    d.recording -> "錄音中\n%.1f s".format(secs)
                    else -> "按住\n說話"
                }, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
        if (d.busy) LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth(0.7f))
        if (d.status.isNotEmpty()) Text(d.status, fontSize = 14.sp)
        if (d.playing != null) OutlinedButton(onClick = { d.stopPlayback() }) { Text("停止播放") }
    }
}

@Composable
private fun TakeRow(d: Demo, t: Demo.Take) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("#%d  %s  %.1f 秒  輸入 %.0f dBFS".format(t.id, t.input.label, t.seconds, t.inDb), fontWeight = FontWeight.Medium)
            val info = when {
                t.error != null -> t.error!!
                t.out == null -> "轉換中…"
                t.live -> t.detail
                else -> "轉換 %.2f 秒（RTF %.2f）".format(t.convertMs / 1000.0, t.rtf)
            }
            Text(info, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { d.playRaw(t) }) { Text("▶ 原始") }
                FilledTonalButton(onClick = { d.playConverted(t) }, enabled = t.out != null) { Text("▶ 轉換") }
                OutlinedButton(onClick = { d.play(t, ab = true) }, enabled = t.out != null) { Text("A/B") }
            }
        }
    }
}

@Composable
private fun MoreCard(d: Demo) {
    Section("設定") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("音量對齊（原始與轉換都調到 -23 dBFS）", Modifier.weight(1f), fontSize = 14.sp)
            Switch(checked = d.levelMatch, onCheckedChange = { d.chooseLevelMatch(it) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("去掉盒子按鈕聲（尾端 ${d.trimClickMs} ms）", Modifier.weight(1f), fontSize = 14.sp)
            Switch(checked = d.trimClickMs > 0, onCheckedChange = { d.chooseTrimClick(if (it) 260 else 0) })
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("模型執行緒", fontSize = 14.sp, modifier = Modifier.width(80.dp))
            listOf(1, 2, 4, 6).forEach { n ->
                if (d.threads == n) FilledTonalButton(onClick = {}) { Text("$n") }
                else OutlinedButton(onClick = { d.chooseThreads(n) }) { Text("$n") }
            }
        }
        Text("模型位置：" + d.modelDir.absolutePath, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(onClick = { d.loadModel() }) { Text("重新載入模型") }
        Spacer(Modifier.height(4.dp))
        Text("紀錄", fontWeight = FontWeight.Bold)
        d.log.take(40).forEach { Text(it, fontSize = 11.sp, lineHeight = 13.sp) }
    }
}
