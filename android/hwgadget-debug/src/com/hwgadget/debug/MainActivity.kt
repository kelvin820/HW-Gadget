package com.hwgadget.debug

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * HW-Gadget: talk to an AI through the box (or the phone's mic), with the pipeline open for developers: which ASR,
 * LLM and TTS answer (管线), the recordings with A/B processing and side-by-side ASR (实验), and the box's link,
 * codec, gain and monitoring (设备). The link and the recordings live in Hub/GadgetService, screen locked or not.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hub.init(this)
        Hub.ui = UiState
        if (UiState.log.isEmpty()) UiState.log.addAll(Hub.logLines)
        UiState.onState(Hub.stateText, Hub.stateConnected)
        enableEdgeToEdge()
        setContent { App() }
        askPermissions()
    }

    private fun askPermissions() {
        // POST_NOTIFICATIONS is a runtime permission from Android 13; on 12 it reads as never granted.
        val need = listOfNotNull(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            if (android.os.Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null,
            Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
        else if (!Hub.ble.isWanted) GadgetService.start(this)
    }

    @Deprecated("framework callback")
    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val denied = perms.filterIndexed { i, _ -> results.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
        if (denied.any { it.startsWith("android.permission.BLUETOOTH") }) {
            UiState.onState("需要蓝牙权限才能找到盒子", false)
        } else if (!Hub.ble.isWanted && getSharedPreferences("hwgadget", MODE_PRIVATE).getBoolean("auto_start", true)) {
            GadgetService.start(this)
        }
    }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    MaterialTheme(colorScheme = scheme) {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        Scaffold(bottomBar = {
            NavigationBar {
                val items = listOf("对话" to Icons.Default.Face, "管线" to Icons.Default.Build,
                    "录制" to Icons.Default.Edit, "实验" to Icons.Default.List, "设备" to Icons.Default.Settings)
                items.forEachIndexed { i, (name, icon) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, null) }, label = { Text(name) })
                }
            }
        }) { pad ->
            Box(Modifier.fillMaxSize().padding(pad)) {
                when (tab) {
                    0 -> ChatScreen()
                    1 -> PipelineScreen()
                    2 -> RecordScreen()
                    3 -> LabScreen()
                    else -> DeviceScreen()
                }
            }
        }
        ReceivingFrame()
    }
}

/**
 * Over every tab, while the box's button is down: a red frame and a tag with the take's length and level as long as
 * its audio keeps arriving over Bluetooth; amber when the button is down but no audio has come for 300 ms.
 */
@Composable
private fun ReceivingFrame() {
    if (!UiState.capturing) return
    var status by remember { mutableStateOf<Triple<Boolean, Double, Double>?>(null) }   // (receiving, s, dBFS)
    LaunchedEffect(Unit) {
        var lastBytes = -1
        var lastGrowNs = System.nanoTime()
        while (true) {
            val c = Hub.liveCapture
            val now = System.nanoTime()
            val b = c?.bytes ?: 0
            if (b != lastBytes && b > 0) {
                lastBytes = b
                lastGrowNs = now
            }
            val receiving = b > 0 && now - lastGrowNs < 300_000_000L
            status = Triple(receiving, c?.seconds ?: 0.0, c?.levelDb ?: -90.0)
            delay(100)
        }
    }
    val (receiving, secs, db) = status ?: Triple(false, 0.0, -90.0)
    val color = if (receiving) Color(0xFFE53935) else Color(0xFFFFA000)
    Box(Modifier.fillMaxSize().border(5.dp, color)) {
        Row(Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.statusBars).padding(top = 4.dp)
            .background(color, RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (receiving) "● 收到盒子音频  %.1f s".format(secs) else "按着按键，但没收到音频…",
                color = Color.White, style = MaterialTheme.typography.labelLarge)
            if (receiving) LinearProgressIndicator(
                progress = { ((db + 70.0) / 70.0).toFloat().coerceIn(0f, 1f) },   // -70 .. 0 dBFS
                modifier = Modifier.width(60.dp).height(6.dp), color = Color.White,
                trackColor = Color.White.copy(alpha = 0.3f), drawStopIndicator = {})
        }
    }
}
