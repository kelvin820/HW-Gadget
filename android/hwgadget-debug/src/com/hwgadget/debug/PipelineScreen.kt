package com.hwgadget.debug

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The models answering each step, their prompts, where replies play, and the providers' API keys. */
@Composable
fun PipelineScreen() {
    var c by remember { mutableStateOf(Ai.config) }
    fun set(n: AiConfig) {
        c = n
        Ai.config = n
    }
    val fetched = remember { mutableStateListOf<String>().apply { addAll(Ai.fetchedModels) } }
    val providers = Ai.providers
    fun models(base: List<String>) = (base + fetched).distinct()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
        .padding(bottom = 24.dp)) {
        Text("管线", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp))
        Text(c.summary(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Section("模式") {
            Picker("对话方式", c.mode, listOf("cascade", "live"), {
                if (it == "live") "实时语音（直进直出）" else "分段：ASR → LLM → TTS"
            }) {
                set(c.copy(mode = it))
                Talk.prewarm()
            }
            Text(if (c.live) "边说边把声音送给模型，放开按键就开始回答，最快；但识别、回答、合成不能分开换模型。打字仍走分段管线。"
                else "三段各自选服务和模型，方便比较；放开按键后才开始识别。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (c.live) Section("实时语音") {
            Picker("服务", c.liveProvider, listOf("gemini", "doubao"), {
                if (it == "doubao") "豆包实时语音 3.0（Seeduplex）" else "Gemini Live"
            }) {
                set(c.copy(liveProvider = it))
                Talk.resetLive()
            }
            if (c.liveProvider == "doubao") {
                Picker("声音", c.liveVoice, Doubao.voices, { v ->
                    when (v) {
                        "zh_female_vv_jupiter_bigtts" -> "Vivi（女）"
                        "zh_female_xiaohe_jupiter_bigtts" -> "小何（女）"
                        "zh_male_yunzhou_jupiter_bigtts" -> "云舟（男）"
                        "zh_male_xiaotian_jupiter_bigtts" -> "小天（男）"
                        else -> v
                    }
                }) {
                    set(c.copy(liveVoice = it))
                    Talk.resetLive()
                }
                Text("按住说话时声音即时送出，放开即判定说完（不必等静音），识别用两遍识别（气音实测错字率约 15%，" +
                    "Gemini 约 27%）。很轻的气音偶尔会被整句忽略。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                ModelField("模型", c.liveModel, (LiveSession.models + fetched.filter {
                    (it.contains("live") || it.contains("native-audio")) && !it.contains("translate") &&
                        !it.contains("transcribe")
                }).distinct()) { set(c.copy(liveModel = it)) }
                Picker("声音", c.ttsVoice, Ai.provider("gemini")?.voices.orEmpty()) { set(c.copy(ttsVoice = it)) }
            }
            OutlinedTextField(c.system, { set(c.copy(system = it)) }, Modifier.fillMaxWidth(),
                label = { Text("系统提示词（新会话才生效）") }, minLines = 3, maxLines = 8)
            val outs = remember { Talk.outputs().map { it.label } }
            Picker("播放到", c.output ?: "System default", outs) {
                set(c.copy(output = if (it == "System default") null else it))
            }
            Text("对话上下文由 Live 会话自己记住；会话断开（闲置或超过约 10 分钟）后从头开始。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (!c.live) {
            Section("串流") {
                SwitchRow("边生成边播", c.stream, "回答逐句送去合成，第一句好了就开始播；关掉则三段依次等完整结果") {
                    set(c.copy(stream = it))
                }
            }

            Section("语音识别 ASR") {
                Picker("服务", c.asrProvider, providers.filter { it.asr != null }.map { it.id },
                    { Ai.provider(it)?.name ?: it }) { set(c.copy(asrProvider = it)) }
                ModelField("模型", c.asrModel, models(Ai.provider(c.asrProvider)?.asrModels.orEmpty())) {
                    set(c.copy(asrModel = it))
                }
                OutlinedTextField(c.asrPrompt, { set(c.copy(asrPrompt = it)) }, Modifier.fillMaxWidth(),
                    label = { Text("识别指示") }, minLines = 2, maxLines = 5)
                Picker("气音提示", c.whisperMode, listOf("auto", "always", "off"), {
                    when (it) { "auto" -> "自动（听出是气音才加）"; "always" -> "每次都加"; else -> "不加" }
                }) { set(c.copy(whisperMode = it)) }
                if (c.whisperMode != "off") OutlinedTextField(c.whisperHint, { set(c.copy(whisperHint = it)) },
                    Modifier.fillMaxWidth(), label = { Text("气音时附加的指示") }, minLines = 2, maxLines = 5)
                SwitchRow("识别前先经过处理链", c.asrProcessed, "处理链在「实验」页设定：${Hub.dsp.describe()}") {
                    set(c.copy(asrProcessed = it))
                }
            }

            Section("对话模型 LLM") {
                Picker("服务", c.llmProvider, providers.filter { it.llm != null }.map { it.id },
                    { Ai.provider(it)?.name ?: it }) { set(c.copy(llmProvider = it)) }
                ModelField("模型", c.llmModel, models(Ai.provider(c.llmProvider)?.llmModels.orEmpty())) {
                    set(c.copy(llmModel = it))
                }
                OutlinedTextField(c.system, { set(c.copy(system = it)) }, Modifier.fillMaxWidth(),
                    label = { Text("系统提示词") }, minLines = 3, maxLines = 8)
                Text("带上前面 ${c.historyTurns} 轮对话", style = MaterialTheme.typography.bodyMedium)
                Slider(c.historyTurns.toFloat(), { set(c.copy(historyTurns = it.toInt())) }, valueRange = 0f..20f, steps = 19)
            }

            Section("语音合成 TTS") {
                SwitchRow("朗读回答", c.ttsOn) { set(c.copy(ttsOn = it)) }
                if (c.ttsOn) {
                    Picker("服务", c.ttsProvider, providers.filter { it.tts != null }.map { it.id },
                        { Ai.provider(it)?.name ?: it }) { set(c.copy(ttsProvider = it)) }
                    val p = Ai.provider(c.ttsProvider)
                    if (c.ttsProvider == AndroidTts.provider.id) {
                        Text("用手机系统的文字转语音（离线、免费，声音较机械）；语言跟着文字自动选。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        ModelField("模型", c.ttsModel, models(p?.ttsModels.orEmpty()).filter { it.contains("tts") }) {
                            set(c.copy(ttsModel = it))
                        }
                        Picker("声音", c.ttsVoice, p?.voices.orEmpty()) { set(c.copy(ttsVoice = it)) }
                        SwitchRow("失败时改用手机内建语音", c.ttsFallback,
                            "配额用完、断网或模型出错时，那一段改由手机系统的语音念出来，对话里会标「备用语音」") {
                            set(c.copy(ttsFallback = it))
                        }
                    }
                }
                val outs = remember { Talk.outputs().map { it.label } }
                Picker("播放到", c.output ?: "System default", outs) {
                    set(c.copy(output = if (it == "System default") null else it))
                }
            }
        }

        Section("API keys") {
            Text("Key 只存在这台手机的 App 里，不会显示或写进日志。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (p in providers.filter { it.id != AndroidTts.provider.id }) KeyRow(p) {
                fetched.clear()
                fetched.addAll(it)
                Ai.fetchedModels = it
            }
            Text("豆包这把 key 是语音端（实时语音 3.0）：管 ASR、TTS 和实时语音；豆包的文字对话模型在火山方舟，需要另一把 key。" +
                "DeepSeek、SenseVoice 之后加。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        OutlinedButton({ set(AiConfig().copy(output = c.output)) }, Modifier.padding(top = 16.dp)) {
            Text("恢复默认设定")
        }
    }
}

@Composable
private fun KeyRow(p: Provider, onModels: (List<String>) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var has by remember { mutableStateOf(Ai.hasKey(p.id)) }
    var editing by remember { mutableStateOf(!has) }
    var key by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(p.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(if (has) "已设定" else "未设定", color = if (has) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (editing) {
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text("${p.name} API key") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Button({
                if (key.isNotBlank()) {
                    Ai.setKey(p.id, key)
                    key = ""
                    has = true
                    editing = false
                    toast(ctx, "已保存")
                }
            }) { Text("保存") }
        } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ editing = true }) { Text("更换") }
            if (p.listModels != null) OutlinedButton({
                status = "连接中…"
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { p.listModels.invoke() } }
                    r.onSuccess {
                        status = "可用，${it.size} 个模型已加到选单"
                        onModels(it)
                    }.onFailure { status = it.message ?: "失败" }
                }
            }) { Text("测试并取得模型") }
        }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
    }
}
