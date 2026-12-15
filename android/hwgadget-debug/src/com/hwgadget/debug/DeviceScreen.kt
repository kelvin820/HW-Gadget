package com.hwgadget.debug

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The box: link, capture format and gain, live monitoring and its delay, the log. */
@Composable
fun DeviceScreen() {
    val ctx = LocalContext.current
    val ble = Hub.ble
    val formats = listOf(16000 to 32, 16000 to 48, 16000 to 64, 16000 to 96, 24000 to 64, 24000 to 96)
    var fmt by remember { mutableStateOf(ble.captureRate to ble.bitrateKbps) }
    var gain by remember { mutableFloatStateOf(Hub.micGain.toFloat()) }
    val mon = Hub.monitor
    var monOn by remember { mutableStateOf(mon.enabled) }
    var monVol by remember { mutableFloatStateOf(mon.volume.toFloat()) }
    var monOut by remember { mutableStateOf(mon.outputLabel ?: "System default") }
    var monDsp by remember { mutableStateOf(Hub.monitorDsp) }
    // The monitor plays the box's own mic: never back on the box's speaker.
    val outs = remember { Talk.outputs().map { it.label }.filter { it != BoxSpeaker.LABEL } }
    var wanted by remember { mutableStateOf(ble.isWanted) }
    var boxMic by remember { mutableStateOf(Hub.boxMic) }
    var boxAfe by remember { mutableStateOf(Hub.boxAfe) }
    var boxAec by remember { mutableStateOf(Hub.boxAec) }
    var callGain by remember { mutableFloatStateOf(Hub.callGainDb.toFloat()) }
    var phoneGain by remember { mutableFloatStateOf(Hub.phoneMicGainDb.toFloat()) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        Text("设备", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp))

        Section("板子") {
            BoardPicker(wanted) { wanted = it }
            if (UiState.formatInfo.isNotEmpty()) Text(UiState.formatInfo, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Section("采集（盒子 → 手机）") {
            Picker("编码", fmt, formats, { (r, k) -> "LC3 ${r / 1000} kHz · $k kb/s" }) {
                fmt = it
                Hub.setFormat(it.first, it.second)
            }
            Text("24 kHz 保留到 12 kHz 的高频（气音）；码率越高高频保留越完整。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("麦克风增益：${gain.toInt()}（50 = 盒子的默认值）", style = MaterialTheme.typography.bodyLarge)
            Slider(gain, { gain = it }, valueRange = 1f..100f, onValueChangeFinished = { Hub.micGain = gain.toInt() })
            SwitchRow("去掉放开按键的咔哒声", Hub.trimClick,
                "盒子会录到自己放开按键的声音（在结尾前约 0.22 秒）。打开时每段盒子录音去掉最后 0.26 秒，" +
                    "存下的录音和实时识别都套用（实时识别因此晚 0.26 秒送出）。气音测试里这个咔哒声让错字率多了约 7 个百分点") {
                Hub.chooseTrimClick(it)
            }
        }

        Section("盒子端处理（在盒子上跑，录音和离线片段都套用）") {
            Picker("麦克风", boxMic, listOf("board", "both", "0", "1"), {
                when (it) { "board" -> "板子预设（1.43C：2 号）"; "both" -> "两颗平均（有梳状滤波）"; "0" -> "只用 1 号（slot 0，远）"; else -> "只用 2 号（slot 1，近嘴）" }
            }) {
                boxMic = it
                Hub.boxMic = it
            }
            Picker("用途", Hub.boxUse, listOf("asr", "call"), {
                if (it == "call") "通话（远程麦克风，给人听）" else "AI 对话（语音识别）"
            }) { Hub.chooseBoxUse(it) }
            if (Hub.boxUse == "call") {
                Text("通话：盒子降噪固定用 NSNet2（全开），下一段录音生效。NSNet2 会把气音压小约 10 dB，" +
                    "下面的增益补在对方听到的声音（监听）上；识别和存下的录音不受影响。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("通话增益：%+d dB".format(callGain.toInt()), style = MaterialTheme.typography.bodyLarge)
                Slider(callGain, { callGain = Math.round(it).toFloat() }, valueRange = 0f..20f, steps = 19,
                    onValueChangeFinished = { Hub.chooseCallGain(callGain.toInt()) })
            } else {
                Picker("识别用的降噪引擎（降噪打开时）", Hub.asrEngine, listOf("webrtc", "nsnet"), {
                    if (it == "webrtc") "WebRTC（识别错字率最低）" else "NSNet2（会吃掉气音，识别不建议）"
                }) { Hub.chooseAsrEngine(it) }
            }
            Picker(if (Hub.boxUse == "call") "回音消除（通话时降噪一直开）" else "降噪 / 回音消除", boxAfe, listOf("default", "off", "ns", "on"), {
                when (it) { "default" -> "盒子预设"; "off" -> "关（原始声音）"; "ns" -> "只降噪"; else -> "降噪 + 回音消除" }
            }) {
                boxAfe = it
                Hub.boxAfe = it
            }
            if (boxAfe == "on" || boxAfe == "default")
                Picker("回音消除模式（盒子喇叭在响时才启用）", boxAec,
                    listOf("default", "voip_low", "sr_low", "sr_high"), {
                        when (it) { "default" -> "盒子预设"; "voip_low" -> "VoIP（消回音强，切掉 4 kHz 以上）"
                            "sr_low" -> "SR 低运算（保留高频，几乎不消回音）"; else -> "SR 高运算（保留高频，几乎不消回音）" }
                    }) {
                    boxAec = it
                    Hub.boxAec = it
                }
            MicMeter()
            Text("即时切换（20 ms 淡入淡出）。电平是切换「之前」每颗麦克风各自的音量：用手指压住一颗，它的条会掉下去，" +
                "就知道哪颗是 1 号。盒子重开机会回到两颗平均，App 连上时会再送一次。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Section("手机端麦克风（对话页按住说话：手机、蓝牙耳机、有线耳机）") {
            Text("增益：%+d dB（0 = 原样；只影响手机端麦克风，不影响盒子）".format(phoneGain.toInt()),
                style = MaterialTheme.typography.bodyLarge)
            Slider(phoneGain, { phoneGain = Math.round(it).toFloat() }, valueRange = -30f..12f, steps = 41,
                onValueChangeFinished = { Hub.choosePhoneMicGain(phoneGain.toInt()) })
            Text("每一块录到就乘上这个增益，监听、实时识别和存下的录音都套用。有线耳机太大声先调到 -12 ~ -18 dB。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SwitchRow("手机的通话处理（回声消除 + 降噪 + 自动增益）", Hub.phoneMicCallFx,
                "用于手机麦克风和有线耳机：改用通话音源，并开系统的 AEC / NS / AGC（手机有提供的才会开，录音格式里会注明）。" +
                    "关掉 = 原始的语音识别音源。蓝牙耳机一直在通话连线上，本来就有处理") {
                Hub.choosePhoneMicCallFx(it)
            }
        }

        Section("耳机实时监听") {
            SwitchRow("说话时把麦克风的声音播到耳机", monOn,
                "盒子、手机麦克风、蓝牙耳机麦克风都适用。用耳机麦克风时，监听走耳机的通话声道，不看下面的「播放到」") {
                monOn = it
                mon.enabled = it
            }
            Text("音量 ${monVol.toInt()} %（超过 100 % 会放大）", style = MaterialTheme.typography.bodyMedium)
            Slider(monVol, {
                monVol = it
                mon.volume = it.toInt()
            }, valueRange = 0f..200f)
            Picker("播放到", monOut, outs) {
                monOut = it
                mon.outputLabel = it
            }
            SwitchRow("监听也经过处理链", monDsp, "多约 35 ms 延迟") {
                monDsp = it
                Hub.monitorDsp = it
            }
            OutlinedButton({
                if (!ble.isReady) toast(ctx, "先连接盒子") else Hub.latency.arm(mon.outputLabel)
            }) { Text("测量延迟") }
            Text(UiState.latency.ifEmpty { "播放提示音让盒子听，算出整条路径的延迟。按下后按住盒子按键约 7 秒，盒子靠近输出、保持安静。" },
                style = MaterialTheme.typography.bodySmall)
        }

        Section("日志") {
            Text(UiState.log.takeLast(20).joinToString("\n").ifEmpty { "（无）" }, fontFamily = FontFamily.Monospace,
                fontSize = 11.sp, lineHeight = 14.sp)
        }
    }
}

/** Each mic slot's live level from the box (asked four times a second while this page shows), the slot in use marked. */
@Composable
private fun MicMeter() {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            Hub.pollMicLevels()
            kotlinx.coroutines.delay(250)
        }
    }
    val lv = Hub.micLevels
    if (lv == null) {
        Text("电平：等盒子回报…（需要新版盒子固件）", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val (mode, l0, l1) = lv
    for ((i, db) in listOf(l0, l1).withIndex()) {
        val used = mode == "both" || mode == "board" || mode == i.toString()
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${i + 1} 号", style = MaterialTheme.typography.bodyMedium,
                color = if (used) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            LevelMeter(db.toDouble(), Modifier.weight(1f), active = used)
        }
    }
    Text("差 %+.1f dB · 正在用：%s".format(l0 - l1, when (mode) { "0" -> "1 号"; "1" -> "2 号"; else -> "两颗平均" }),
        style = MaterialTheme.typography.bodySmall)
}
