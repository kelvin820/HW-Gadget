package com.hwgadget.debug

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
fun ChatScreen() {
    val ctx = LocalContext.current
    val turns = Talk.turns
    val list = rememberLazyListState()
    var confirmClear by remember { mutableStateOf(false) }
    val cfg = remember(Talk.busy, turns.size) { Ai.config }

    LaunchedEffect(turns.size, turns.lastOrNull()?.reply, turns.lastOrNull()?.error) {
        if (turns.isNotEmpty()) list.animateScrollToItem(turns.size - 1)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        // Status: the box's link, the pipeline, the conversation switch.
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(
                if (UiState.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline))
            Spacer(Modifier.size(8.dp))
            Text(if (UiState.connected) "盒子已连接" else UiState.stateText,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1)
            Text("自动回答", style = MaterialTheme.typography.bodySmall)
            Switch(Talk.auto, { Talk.setAuto(ctx, it) }, Modifier.padding(start = 6.dp))
            IconButton({ confirmClear = true }) { Icon(Icons.Default.Delete, "清空对话") }
        }
        AssistChip(onClick = {}, label = { Text(cfg.summary(), maxLines = 1) },
            modifier = Modifier.padding(horizontal = 16.dp))

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (turns.isEmpty()) item {
                Text(if (Talk.auto) "按盒子的按键说话，或按住下面的按钮用手机麦克风说。回答会在选定的输出播放。"
                    else "自动回答已关：录音只会存进「实验」。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 24.dp))
            }
            items(turns, key = { it.id }) { t -> TurnView(t) }
        }

        LiveBar()
        InputBar()
    }

    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        title = { Text("清空对话？") }, text = { Text("对话纪录和合成的语音会删除；录音保留在「实验」里。") },
        confirmButton = { TextButton({ Talk.clear(); confirmClear = false }) { Text("清空") } },
        dismissButton = { TextButton({ confirmClear = false }) { Text("取消") } })
}

@Composable
private fun TurnView(t: Turn) {
    val meta = MaterialTheme.typography.labelSmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth()) {
        // The user's side, right.
        Column(Modifier.align(Alignment.End).widthIn(max = 320.dp), horizontalAlignment = Alignment.End) {
            Surface(shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Text(t.heard ?: if (t.stage.isNotEmpty()) t.stage else "…",
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val src = when (t.source) { "box" -> "盒子"; "phone" -> "手机麦克风"; else -> "文字" }
                Text(src + (if (t.audio != null) " · ${t.format}" else "") +
                    (if (t.asrMs > 0) " · 识别 ${ms(t.asrMs)}" else ""), style = meta, color = dim)
                if (t.audio != null) IconButton({ Talk.playFile(t.audio) }, Modifier.size(28.dp)) {
                    Icon(Icons.Default.PlayArrow, "播放原音", Modifier.size(18.dp))
                }
            }
        }
        // The model's side, left.
        if (t.reply != null || (t.heard != null && t.stage.isNotEmpty()) || t.error != null) {
            Column(Modifier.widthIn(max = 320.dp)) {
                if (t.reply != null || t.stage.isNotEmpty()) Surface(shape = RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(t.reply ?: t.stage, Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        fontFamily = if (t.reply != null) FontFamily.Serif else FontFamily.Default)
                }
                if (t.error != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t.error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f, fill = false))
                    IconButton({ Talk.retry(t) }, Modifier.size(32.dp)) { Icon(Icons.Default.Refresh, "重试") }
                }
                if (t.reply != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    val parts = ArrayList<String>()
                    if (t.firstAudioMs > 0) parts.add("首音 ${ms(t.firstAudioMs)}")
                    else if (t.firstTextMs > 0) parts.add("首字 ${ms(t.firstTextMs)}")
                    if (t.llmMs > 0) parts.add("回答 ${ms(t.llmMs)}")
                    if (t.ttsMs > 0) parts.add("语音 ${ms(t.ttsMs)}")
                    if (t.totalMs > 0) parts.add("共 ${ms(t.totalMs)}")
                    Text(parts.joinToString(" · "), style = meta, color = dim)
                    if (t.speech != null) IconButton({ Talk.playFile(t.speech) }, Modifier.size(28.dp)) {
                        Icon(Icons.Default.PlayArrow, "重播回答", Modifier.size(18.dp))
                    }
                }
                if (t.via.isNotEmpty() && t.reply != null) Text(t.via, style = meta, color = dim)
            }
        }
    }
}

/** While the box records: its level and length. */
@Composable
private fun LiveBar() {
    var text by remember { mutableStateOf("") }
    LaunchedEffect(UiState.capturing) {
        while (UiState.capturing) {
            val c = Hub.liveCapture
            text = if (c != null) "盒子录音中 %.1f s · %.0f dBFS".format(c.seconds, c.levelDb) else "盒子录音中…"
            delay(100)
        }
        text = ""
    }
    if (text.isNotEmpty()) Text(text, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun InputBar() {
    val ctx = LocalContext.current
    val mic = remember { PhoneMic() }
    var holding by remember { mutableStateOf(false) }
    var level by remember { mutableDoubleStateOf(-90.0) }
    var text by remember { mutableStateOf("") }

    LaunchedEffect(holding) {
        while (holding) {
            level = mic.levelDb
            delay(80)
        }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = if (holding) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.fillMaxWidth().height(52.dp).pointerInput(Unit) {
                detectTapGestures(onPress = {
                    if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        toast(ctx, "需要麦克风权限")
                        return@detectTapGestures
                    }
                    Talk.stopPlayback()
                    val live = Talk.liveBegin("phone", mic.rate, "phone mic 16 kHz")
                    mic.onPcm = if (live) { pcm, n -> Talk.liveAudio(pcm, n, mic.rate) } else null
                    if (!mic.start()) {
                        Talk.liveStop()
                        toast(ctx, "手机麦克风打不开")
                        return@detectTapGestures
                    }
                    holding = true
                    val t0 = System.nanoTime()
                    tryAwaitRelease()
                    holding = false
                    val pcm = mic.stop()
                    Talk.liveStop()
                    if (pcm.size < mic.rate * 3 / 10) {
                        toast(ctx, "太短了，按住说话")
                        return@detectTapGestures
                    }
                    var peak = 1
                    for (v in pcm) peak = maxOf(peak, kotlin.math.abs(v.toInt()))
                    val r = Hub.saveRecording("phone", pcm, mic.rate, "phone mic 16 kHz",
                        (System.nanoTime() - t0) / 1e9, 0, 20 * kotlin.math.log10(peak / 32768.0), false)
                    if (r != null) Talk.onRecording(r, "phone")
                })
            }) {
            Box(contentAlignment = Alignment.Center) {
                Text(if (holding) "放开送出 · %.0f dBFS".format(level) else "按住用手机麦克风说话",
                    color = if (holding) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
            OutlinedTextField(text, { text = it }, Modifier.weight(1f), placeholder = { Text("或打字测试 LLM 和 TTS") },
                maxLines = 3)
            IconButton({
                if (text.isNotBlank()) {
                    Talk.sendText(text.trim())
                    text = ""
                }
            }) { Icon(Icons.AutoMirrored.Filled.Send, "送出") }
        }
    }
}
