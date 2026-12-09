package com.hwgadget.debug

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The 设备 tab's board list: every board this phone has used, with its nickname and model, which of them are in
 * debug mode nearby (after 扫描附近), and the one in use. Tap a board to switch to it.
 */
@Composable
fun BoardPicker(wanted: Boolean, onWanted: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val ble = Hub.ble
    var renaming by remember { mutableStateOf<Boards.Board?>(null) }
    var forgetting by remember { mutableStateOf<Boards.Board?>(null) }

    Text(UiState.stateText, style = MaterialTheme.typography.bodyLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({
            if (ble.isWanted) GadgetService.stop(ctx) else GadgetService.start(ctx)
            onWanted(!wanted)
        }, enabled = wanted || ble.currentAddr != null) { Text(if (wanted) "断开" else "连接") }
        OutlinedButton({ if (ble.discovering) ble.stopDiscovery() else ble.startDiscovery() }) {
            Text(if (ble.discovering) "扫描中…（停止）" else "扫描附近")
        }
    }
    if (ble.boards.list.isEmpty()) {
        Text("还没有板子。先让板子进入 Debug 模式（板上 设置 → Debug mode），再按「扫描附近」。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    for (b in ble.boards.list) {
        val current = b.addr == ble.currentAddr
        val rssi = ble.nearby[b.addr]
        val where = when {
            current && ble.connected -> "使用中 · 已连接"
            current -> "使用中 · 等它广播"
            rssi != null -> "附近 · $rssi dBm"
            ble.discovering -> "扫描中…"
            else -> "不在附近（或在 Muse 模式）"
        }
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().clickable(enabled = !current) {
                ble.select(b.addr)
                GadgetService.start(ctx)
                onWanted(true)
            }.padding(vertical = 2.dp)) {
            Column(Modifier.weight(1f)) {
                Text((if (current) "● " else "") + b.label + (if (b.shortModel.isNotEmpty()) "  ${b.shortModel}" else ""),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                Text((if (b.nick.isNotEmpty()) "${b.name} · " else "") + where,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton({ renaming = b }) { Text("改名") }
            TextButton({ forgetting = b }) { Text("忘记") }
        }
    }
    if (ble.isReady) {
        OutlinedButton({
            if (ble.bootToMuse()) toast(ctx, "板子正在重启回 Muse 模式")
        }) { Text("让这块板子回 Muse 模式") }
    }

    renaming?.let { b ->
        var text by remember(b.addr) { mutableStateOf(b.nick) }
        AlertDialog(onDismissRequest = { renaming = null },
            title = { Text("给 ${b.name} 取名") },
            text = {
                OutlinedTextField(text, { text = it }, singleLine = true, label = { Text("名字（如 143-A）") },
                    modifier = Modifier.fillMaxWidth())
            },
            confirmButton = { TextButton({ ble.boards.rename(b.addr, text); renaming = null }) { Text("保存") } },
            dismissButton = { TextButton({ renaming = null }) { Text("取消") } })
    }
    forgetting?.let { b ->
        AlertDialog(onDismissRequest = { forgetting = null },
            title = { Text("忘记 ${b.label}？") },
            text = { Text("从列表移除；它是当前板子的话也会断开。之后扫描到它会再出现（名字要重新取）。") },
            confirmButton = { TextButton({ ble.forget(b.addr); forgetting = null }) { Text("忘记") } },
            dismissButton = { TextButton({ forgetting = null }) { Text("取消") } })
    }
}
