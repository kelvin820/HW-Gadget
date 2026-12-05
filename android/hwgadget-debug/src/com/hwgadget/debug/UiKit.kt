package com.hwgadget.debug

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

/** Hub's callbacks as Compose state: the screens read these, whichever one is showing. */
object UiState : Hub.Ui {
    var stateText by mutableStateOf("未连接")
    var connected by mutableStateOf(false)
    var formatInfo by mutableStateOf("")
    var capturing by mutableStateOf(false)
    var captureEnd by mutableStateOf("")
    /** Bumped when the recordings change (Hub.recordings is a plain list). */
    var recVersion by mutableStateOf(0)
    var latency by mutableStateOf("")
    val log = mutableStateListOf<String>()

    override fun onState(text: String, connected: Boolean) {
        stateText = text
        this.connected = connected
    }
    override fun onLog(line: String) {
        log.add(line)
        while (log.size > 40) log.removeAt(0)
    }
    override fun onFormatInfo(text: String) { formatInfo = text }
    override fun onCaptureStart() { capturing = true }
    override fun onCaptureEnd(text: String) {
        capturing = false
        captureEnd = text
    }
    override fun onRecordings(newest: Recording?) { recVersion++ }
    override fun onLatency(text: String) { latency = text }
}

@Composable
fun Section(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
        }
    }
}

@Composable
fun SwitchRow(title: String, checked: Boolean, sub: String? = null, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange)
    }
}

/** A labelled value with a menu of choices. */
@Composable
fun <T> Picker(label: String, value: T, options: List<T>, show: (T) -> String = { it.toString() },
               onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Box {
            OutlinedButton(onClick = { open = true }) {
                Text(show(value), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Default.ArrowDropDown, null)
            }
            DropdownMenu(open, { open = false }) {
                for (o in options) DropdownMenuItem(text = { Text(show(o)) }, onClick = {
                    open = false
                    onPick(o)
                })
            }
        }
    }
}

/** A free-text model name (any the service offers), with the known ones in a menu. */
@Composable
fun ModelField(label: String, value: String, options: List<String>, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var text by remember(value) { mutableStateOf(value) }
    Box {
        OutlinedTextField(text, {
            text = it
            onChange(it.trim())
        }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            trailingIcon = { IconButton({ open = true }) { Icon(Icons.Default.ArrowDropDown, "选择") } })
        DropdownMenu(open, { open = false }) {
            for (o in options) DropdownMenuItem(text = { Text(o) }, onClick = {
                open = false
                text = o
                onChange(o)
            })
        }
    }
}

fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

/** Copies a file to Download/HW-Gadget. */
fun exportToDownloads(ctx: Context, file: File) {
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, file.name)
        put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
        put(MediaStore.Downloads.RELATIVE_PATH, "Download/HW-Gadget")
    }
    val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    if (uri == null) {
        toast(ctx, "导出失败")
        return
    }
    ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
    toast(ctx, "已存到 Download/HW-Gadget/${file.name}")
}

fun ms(v: Long) = if (v < 1000) "$v ms" else "%.1f s".format(v / 1000.0)
