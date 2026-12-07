# 氣音 → ASR：Whisper-to-Normal 轉換研究報告

2026-12-05 · 目標：讓 HW-Gadget（盒子錄氣音 → 手機 → ASR）的識別率更高

## 一句話結論

**要提高 ASR 成功率，最有效的路不是「先把氣音轉成正常聲再識別」，而是「直接用聽得懂氣音的 ASR」。**
W2N 轉換是給「人聽」或給「不能換的 ASR」用的；它目前最好的成績（中文 CER 22.9% → 16.9%）仍遠不如一個用氣音資料微調過的 ASR（18.9% → 4–7%）。

## 1. 問題有多大

| 資料 | ASR | 正常說話 | 氣音 | 來源 |
|---|---|---|---|---|
| AISHELL6-Whisper（中文，30 h 成對） | Whisper large-v3 原版 | CER 3.95% | CER 18.93% | [arXiv 2509.23833](https://arxiv.org/abs/2509.23833) |
| CHAINS（英文） | Whisper 原版 | WER 16.7% | WER 18.8% | [arXiv 2407.21211](https://arxiv.org/pdf/2407.21211) |
| wTIMIT（英文） | Google Cloud STT | — | WER 44.7% | [WESPER](https://arxiv.org/pdf/2303.01639) |

越新、越大的模型對氣音越不敏感（Whisper 英文只差 2 個點）；中文和小模型差很多。

## 2. 三條路的成績比較

### A. 直接讓 ASR 懂氣音（最有效）

- **AISHELL6-Whisper 基線**：Whisper large-v3 在 30 h 中文氣音上微調 → CER 18.93% → **6.69%**；加上氣音/正常平行訓練 + 投影層 → 4.34%；再加嘴型影像 → 4.13%。資料集在 Hugging Face 公開（[SMIIP-lab/AISHELL6-Whisper](https://huggingface.co/datasets/SMIIP-lab/AISHELL6-Whisper)，需申請）。
- **Whisper-Aware LLM**（[arXiv 2608.10836](https://arxiv.org/html/2608.10836)）宣稱在同一資料上 CER 1.31%，並列出 **Seed-ASR（豆包）1.58%**。這篇我沒核實評測設定，但它暗示：**豆包這類大型商用 ASR 本身就很能聽氣音**，值得直接測。
- 英文：WavLM 微調 9.2% WER（CHAINS）；狀態空間模型在 wTIMIT US 5.97%（[arXiv 2506.16969](https://arxiv.org/html/2506.16969)）。

### B. Whisper-to-Normal 轉換（W2N）再丟給一般 ASR

| 模型 | 年份 | 做法 | 成績 | 即時？ | 程式碼 |
|---|---|---|---|---|---|
| **FlowW2N** | 2026.03 | Whisper encoder 內容特徵 + ECAPA 說話人 → 24 層 DiT flow-matching（10 步）→ VAE 解碼成波形；**只用合成的氣音/正常配對訓練** | **英文 SOTA**：wTIMIT WER 14.0%、CHAINS 17.9%（NeMo ASR），比前人相對降 26–46% | 否，沒給速度 | 未公開 |
| **WhisperVC** | 2025.11 | 微調 Whisper-large-v3 編碼器 + Conformer VAE（soft-DTW 對齊）→ 粗 mel + OT-CFM 精修 → HiFi-GAN | **中文最佳**：AISHELL6 CER 22.9% → 16.9%；wTIMIT CER 11.4%（WESPER 30.7%） | 否（作者說即時是未來工作） | 只有 demo 頁 |
| **WESPER** | 2023 | 自監督 HuBERT 式編碼器（氣音與正常映到同一套單元）→ 去掉時長的 FastSpeech2 → HiFi-GAN；不需配對資料 | wTIMIT（Google STT）WER 44.7% → 26.7% | **是**：GPU RTF 0.05、M1 Max CPU RTF 0.1 | demo 程式（rkmt/wesper-demo） |
| DistillW2N | 2025 | HuBERT-Soft 蒸餾的輕量版 | 別人重測 WER > 100%，不可用 | 是 | tan90xx/distillw2n |
| CLARIS | 2026 | 輕量自回歸，氣音與構音障礙 | wTIMIT WER 12%（摘要數字，未核實） | 未知 | 未知 |

**SOTA 怎麼做到的（共同套路）**：
1. 用大型 ASR/自監督模型（Whisper encoder、HuBERT）抽「說了什麼」的內容特徵——這一步本身就對氣音較穩；
2. 另外抽說話人特徵（音色），因為氣音沒有基頻，要靠模型「補」出音高；
3. 用生成模型（flow matching / diffusion / GAN 聲碼器）從內容 + 音色合成正常語音；
4. 缺配對資料就**合成氣音**（LPC 去聲帶、DDSP 去諧波、TTS 生成氣音，如 [WhispSynth/CosyWhisper](https://arxiv.org/pdf/2603.14853)）。

**關鍵觀察**：第 1 步的編碼器已經「聽懂」了，後面再合成語音又送一次 ASR，等於繞了一圈還會引入錯誤。這就是 W2N 對識別率的幫助有天花板的原因。

### C. 傳統 DSP 前處理（App 已實作，正在測）

- **共振峰下移 / 頻率扭曲（VTLN）**：證據最強，UT Dallas 2014 報告 WER 27.7% → 17.5%（但跟其他方法一起算，未單獨隔離）（[TASLP](https://personal.utdallas.edu/~hynek/pdfs/TASLP-WhisperASR_wShabnam.pdf)）。
- 單純加增益/AGC：不增加信噪比，只對「太小聲被 ASR 當成靜音」有幫助。
- 降噪：氣音本身就像噪聲，可能被誤傷。
- 優點是零延遲、可放在盒子上；效果預期是「小幅」，要用實驗頁的 CER 對比工具實測。

## 3. 建議

### 手機端

1. **先換 ASR，別先做轉換**。順序：
   - 現在就能測：Gemini（`gemini-3.5-flash-lite` vs `gemini-3.8-flash` vs `gemini-3.5-transcribe`），用實驗頁 CER 對比。
   - 下一步加 **豆包 / Seed-ASR**（論文顯示在中文氣音 CER 1.58%），這是投入最小、預期收益最大的一步。
2. **離線方案**（不想依賴雲端時）：用 AISHELL6-Whisper 微調 **SenseVoice-Small 或 Whisper-small/turbo**，轉 ONNX/int8，用 sherpa-onnx 在手機跑。預期中文氣音 CER 從近 20% 降到個位數。這需要一台 GPU 機器做微調。
3. **W2N 只在需要「把氣音變成正常聲給人聽」時做**（例如對方要聽你的聲音）：
   - 要即時 → WESPER 架構（HuBERT-base ≈ 95M 參數 + FastSpeech2 + HiFi-GAN），int8 後在手機 NPU/GPU 上可接近即時，但需要自己用中文重訓。
   - 要品質 → WhisperVC（中文）或 FlowW2N（英文）思路，但都不即時、沒程式碼，屬研究專案。

### 盒子端（ESP32-S3，240 MHz 雙核、PSRAM 數 MB）

- **任何神經網路 W2N 都放不下也跑不動**（最小的也近 1 億參數；盒子實際能跑的是 < 1M 參數的小模型，如喚醒詞）。
- 盒子適合做 **DSP**：高通、AGC、共振峰下移（24 kHz 每 10 ms 兩次 1024 點 FFT，用 esp-dsp 約佔一核的幾 %），再加一個**氣音偵測**（看低頻諧波/基頻是否存在）讓手機知道要切換氣音專用 ASR 或提示詞。
- 前提：先在手機上用 CER 對比確認某個 DSP 組合真的有效，再移植到盒子。

## 4. 下一步實驗（已做好工具）

實驗頁新增「氣音方案對比（用 CER 打分）」：

1. 用盒子氣音錄 5 句左右、內容已知的句子（建議含數字、專有名詞、短句與長句各幾句）。
2. 每段在「這段實際說的話」填標準答案（會自動存在錄音旁邊）。
3. 按「開始對比」：同一段跑 7 種處理（原始 / AGC / AGC+降噪 / AGC+齒音增強 / 下移 5、10、15% + AGC），各自顯示識別結果和 CER，最好的標 ★。
4. 換 ASR 模型（管線頁）再跑一次，比較「換模型」和「換處理」哪個收益大。

預期：如果處理間的 CER 差異只有 1–3 個點、而換模型差 10 個點以上，那就證實「換 ASR」是正路。

## 來源

- FlowW2N — https://arxiv.org/html/2603.04296
- WhisperVC — https://arxiv.org/abs/2511.01056 · demo https://demo-whispervc.github.io/demo-whispervc/
- WESPER — https://arxiv.org/pdf/2303.01639
- DistillW2N — https://tan90xx.github.io/distillw2n
- WhispSynth — https://arxiv.org/pdf/2603.14853
- CLARIS — https://dl.acm.org/doi/10.1145/3772318.3791734
- AISHELL6-Whisper — https://arxiv.org/abs/2509.23833
- Whisper-Aware LLM — https://arxiv.org/html/2608.10836
- 自監督氣音 ASR — https://arxiv.org/pdf/2407.21211
- 狀態空間氣音 ASR — https://arxiv.org/html/2506.16969
- UT Dallas 氣音 ASR — https://personal.utdallas.edu/~hynek/pdfs/TASLP-WhisperASR_wShabnam.pdf
