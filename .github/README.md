# HW-Gadget

把 Waveshare ESP32-S3 AMOLED 盒子做成**錄音／對話的前端**：按住盒子的按鍵說話，聲音經 BLE 送到手機 App，App 做處理、語音識別（ASR）、AI 回答（LLM）和語音合成（TTS），再播到耳機。目前主要在研究**氣音（悄悄話）的識別率**。

本倉是 Meta [facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk) 的 fork。Meta 原本的說明在根目錄 [README.md](../README.md)，那些檔案我們不改。這份 README 只講 **HW-Gadget 加了什麼**。

> GitHub 首頁顯示的是這個檔案（`.github/README.md` 優先於根目錄的 README）。

---

## 目錄

1. [硬體與整體架構](#1-硬體與整體架構)
2. [盒子韌體（Box）](#2-盒子韌體box)
3. [手機 App（HW-Gadget）](#3-手機-apphw-gadget)
4. [環境設定、建置與燒錄（Windows）](#4-環境設定建置與燒錄windows)
5. [測試工具](#5-測試工具)
6. [開發歷程](#6-開發歷程)
7. [現況與待辦](#7-現況與待辦)
8. [一定要注意的事](#8-一定要注意的事)
9. [檔案地圖](#9-檔案地圖)

---

## 1. 硬體與整體架構

| 項目 | 型號／設定 |
|---|---|
| 盒子 | Waveshare **ESP32-S3-Touch-AMOLED-1.75C**（ES7210 雙麥克風 codec），USB 序列埠在開發機上是 COM8 |
| 手機 | Android 13 以上（開發用 Galaxy Z Fold，adb 序號 `R5GL75M2VCD`） |
| 耳機 | 任何藍牙耳機（測過 HUAWEI FreeClip 2） |
| 雲端 | Google Gemini（ASR、LLM、TTS、Live）；豆包等之後加 |

```mermaid
flowchart LR
  subgraph Box["盒子 ESP32-S3（BLE debug 映像）"]
    MIC["雙麥克風<br/>24 kHz"] --> MIX["麥克風選擇<br/>both / 0 / 1"] --> ENC["LC3 編碼<br/>16 或 24 kHz"]
    BTN["按鍵 PTT"] --> ENC
    ENC -->|沒連手機| Q["離線錄音佇列"]
  end
  ENC -->|"BLE（musegadgets 協定）"| BLE
  Q -->|重連後補抓| BLE
  subgraph Phone["手機 App"]
    BLE["GadgetBle<br/>前景服務常駐"] --> DEC["SBC/LC3 解碼<br/>（NDK）"] --> REC["錄音存檔 WAV"]
    DEC --> MON["即時監聽"]
    REC --> DSP["處理鏈（可選）<br/>濁化・下移・AGC…"] --> ASR --> LLM --> TTS
  end
  TTS --> EAR["耳機"]
  MON --> EAR
```

---

## 2. 盒子韌體（Box）

### 2.1 雙映像：Muse 與 BLE debug 並存

Flash 的兩個 OTA 槽各放一個映像，用序列埠指令切換，**切來切去 Muse 的配對都會保留**。

| 槽位 | 位址 | 映像 | 用途 |
|---|---|---|---|
| ota_0 | `0x20000` | 標準 Muse 映像（Wi-Fi） | Meta 原本的 Muse gadget，和 Muse 配對使用 |
| ota_1 | `0x420000` | **BLE debug 映像**（`CONFIG_MUSE_BLE_DEBUG_IMAGE`） | 我們的開發用映像，連 HW-Gadget App |

序列埠指令（兩個映像都有，115200 baud）：

```
>bootmode                     回報 @bootmode <muse|debug> slot=… other=… <版本>
>bootmode=debug               切到 BLE debug 映像並重開
>bootmode=muse                切回 Muse 映像並重開
>bootmode=switch              切到另一個槽
```

### 2.2 BLE debug 映像做了什麼

- **保留 Muse 的螢幕 UI**，但**不開 Wi-Fi、不啟動 Muse session、不讀也不清 Muse 的配對資料**。
- 以 `DBG-<MAC 後 6 碼>`（例如 `DBG-620434`）廣播，用隨機位址，不帶 Muse 的 UUID，**任何手機都能連、不需要 token**。所以這個映像只能用在開發。
- **按鍵說話（PTT）**：音訊用 musegadgets BLE 協定送出。
  - 編碼：LC3 16 kHz 或 **24 kHz**（保留到 12 kHz 的高頻，給氣音用），也支援 SBC。碼率由 App 選（32–96 kb/s）。
  - 單次按壓最長 **120 秒**（Muse 映像維持 15 秒）。
  - 麥克風 I2S 匯流排在這個映像跑 24 kHz（`MUSE_AUDIO_BUS_RATE`）。
- **離線錄音**：沒連手機時按鍵，錄音進盒子的離線佇列；手機重連後 App 自動抓回來，再清空佇列（`CONFIG_MUSE_GADGET_BLE_ROUTE_BLE_ONLY`）。
- **麥克風選擇（實驗中，暫停）**：App 透過 Nordic UART 文字指令控制：
  - `box.mic both|0|1`：兩顆平均、只用 slot 0、只用 slot 1，切換時 20 ms 淡入淡出。
  - `box?`：回報每顆麥克風最近 250 ms 的電平和目前的選擇。
  - 已知問題：兩個 slot 的電平看起來一樣，原因還沒查清楚（見[待辦](#7-現況與待辦)）。
- 麥克風增益：App 用 `set_mic_gain` 設定（50 是盒子預設）。

### 2.3 改到的韌體檔案

新增：`esp32/main/boot_mode.c/.h`、`esp32/devices/sdkconfig.muse-ble-debug`。

小幅修改（為了 debug 映像，Muse 映像的行為不變）：

- `esp32/main/`：`app.c`（`run_ble_debug()`，在 Wi-Fi 和配對檢查之前進入）、`ble_server.c`（DBG- 名稱）、`mg_glue.c`、`sdk_token_console.c`、`CMakeLists.txt`
- `esp32/components/muse/`：`muse_audio.c/.h`（24 kHz 匯流排、重取樣、麥克風選擇與電平）、`muse_audio_tx_esp.c`、`muse_voice.c`、`boards/board_waveshare_s3_175c.c`
- `esp32/components/muse_gadget_ble/`：`Kconfig`、`mg_ble.c/.h`、`mg_voice.c/.h`、`mg_config.h`（debug 映像不做 proof、120 秒上限、24 kHz LC3）
- `esp32/tools/mg_ble_client.py`：能用名稱找到 `DBG-` 盒子

以後要從 Meta 上游合併新版時，衝突只會出現在上面這些檔案。

---

## 3. 手機 App（HW-Gadget）

位置：[`android/hwgadget-debug`](../android/hwgadget-debug)。Kotlin + Jetpack Compose（Material 3），套件名 `com.hwgadget.debug`，minSdk 33，版本 0.2。

App 定位是**給開發者用的對話式 AI 客戶端**，介面是簡體中文，分四個分頁：

### 對話（`ChatScreen.kt`）

- 三種輸入：按盒子按鍵說話、按住手機上的按鈕用手機麥克風、打字。
- 每一輪顯示：識別結果、AI 回答、各段耗時（ASR / LLM / TTS、第一個字和第一個聲音的時間），可重播原音和合成語音。
- 「自动回答」開關：關掉時錄音只存進「實驗」，不送 AI。
- 盒子有聲音進來時，每個分頁都會出現紅框（沒聲音時是黃框）。

### 管線（`PipelineScreen.kt`、`Ai.kt`、`Gemini.kt`、`Live.kt`）

- **兩種模式**：
  - 分段：ASR → LLM → TTS，每段可以分別選服務和模型。可開「边生成边播」，邊生成邊逐句合成播放。
  - **Gemini Live**：語音直進直出（WebSocket），最快，但不能分開換模型。
- 預設模型：`gemini-3.5-flash-lite`（ASR、LLM）、`gemini-3.8-flash-tts`（TTS）、`gemini-4-live`。Gemini 2.x 對新 key 已停用，App 會自動改用目前的預設。
- 手機內建 TTS（`AndroidTts.kt`）可以當服務，也是雲端 TTS 失敗（配額、斷網）時的備用語音。
- **氣音提示**（自动／每次都加／不加）：自動模式下，App 判斷這段錄音是氣音時，會在 ASR 指示後面加一段說明。
- 「识别前先经过处理链」：ASR 前先套用「實驗」頁設定的處理鏈。
- **API key 由使用者自己在 App 裡輸入**，只存在 App 的私有設定，只放在 HTTP header，不寫日誌。

### 實驗（`LabScreen.kt`、`Dsp.kt`、`Cer.kt`）

- 錄音清單：播放、波形／頻譜、原始和處理後 A/B 比較、匯出 WAV 到 `Download/HW-Gadget`，長按可多選刪除。
- **氣音判斷**：每段錄音顯示「判断：气音／正常发声（有音高的帧 N%）」。
- **同一段跑多個 ASR**：比較不同模型。
- **氣音方案對比（CER 打分）**：填這段的標準答案，跑 9 種處理，各自算錯字率（CER），最好的標 ★，並可一鍵設成處理鏈。
- **批次評測（平均 CER）**：所有有標準答案的錄音，一次跑多種處理、有沒有氣音提示各一次，分別算出氣音和正常發聲的平均 CER。最多 4 個請求並行，可以中途停止。
- **處理鏈**（手機端，原始錄音一律保留）：高通、降噪、**濁化（LPC）**、**共振峰下移**、齒音增強、AGC、限幅。
- CER 計分前會把繁體轉成簡體（ICU）；阿拉伯數字和中文數字不會互換。

### 設備（`DeviceScreen.kt`、`Hub.kt`、`GadgetBle.kt`、`Monitor.kt`、`Latency.kt`）

- 連線狀態和重新掃描；錄音格式（LC3 16/24 kHz、碼率）；麥克風增益；麥克風選擇和每顆的電平條。
- **即時監聽**：按鍵說話時，聲音即時播到選定的輸出（耳機），有開關和 0–200% 音量。
- **测量延迟**：在輸出端播 chirp，從盒子傳回的音訊找出來，算出整個迴路的延遲。
- 日誌。

### 背景與連線

- `GadgetService` 前景服務（connectedDevice）在螢幕鎖著時維持連線；`Hub` 負責連線和錄音，Activity 只負責顯示。
- 斷線後用 autoConnect 自動重連，藍牙重開時也會重新連；「重新扫描」會忘記目前這顆盒子。
- 解碼器是 NDK 原生的 SBC/LC3（`jni/mgcodec.c`，直接編譯 `xplat/libsbc`、`xplat/liblc3`）。

### 研究文件

- [`docs/whisper-asr-report.md`](../android/hwgadget-debug/docs/whisper-asr-report.md)：氣音轉正常語音（W2N）和氣音 ASR 的研究報告，包括 SOTA 模型和手機／盒子上的建議做法。
- [`docs/whisper-test-procedure.html`](../android/hwgadget-debug/docs/whisper-test-procedure.html)：給測試同事的逐步流程，含 16 句測試句和紀錄表。

---

## 4. 環境設定、建置與燒錄（Windows）

### 4.1 韌體

**環境**

- ESP-IDF **v6.0.3**，裝在 `C:\esp\esp-idf-v6.0.3`。需要 Python 3.12 在 PATH 上。
- 倉庫路徑有空格（`Muse Gadget`），ESP-IDF 不接受，所以建一個 junction：
  ```powershell
  New-Item -ItemType Junction -Path C:\esp\muse -Target "C:\Users\<你>\Muse Gadget\muse-gadget-sdk"
  ```
- 中文字幕：在倉庫外建一個 `C:\esp\sdkconfig.local-cjk`，內容只有一行 `CONFIG_MUSE_CJK_FONT=y`。

**建置兩個映像**（PowerShell）

```powershell
Set-ExecutionPolicy -Scope Process Bypass
$env:PATH = "<Python312 路徑>;<Python312\Scripts 路徑>;" + $env:PATH
. C:\esp\esp-idf-v6.0.3\export.ps1
Set-Location C:\esp\muse\esp32

$BASE = "sdkconfig.defaults;devices/sdkconfig.muse;devices/sdkconfig.muse-waveshare-s3-175c;C:/esp/sdkconfig.local-cjk"

# Muse 映像（ota_0）
idf.py -B build-muse-waveshare-s3-175c -DIDF_TARGET=esp32s3 `
  "-DSDKCONFIG=build-muse-waveshare-s3-175c/sdkconfig" "-DSDKCONFIG_DEFAULTS=$BASE" build

# BLE debug 映像（ota_1）
idf.py -B build-muse-waveshare-s3-175c-ble-debug -DIDF_TARGET=esp32s3 `
  "-DSDKCONFIG=build-muse-waveshare-s3-175c-ble-debug/sdkconfig" `
  "-DSDKCONFIG_DEFAULTS=$BASE;devices/sdkconfig.muse-ble-debug" build
```

> 改了 `sdkconfig.muse-ble-debug` 之後，要先刪掉 `build-…-ble-debug/sdkconfig` 再建置，新的設定才會生效。

**燒錄**

```powershell
$PY = "$env:USERPROFILE\.espressif\python_env\idf6.0_py3.12_env\Scripts\python.exe"
$M = "build-muse-waveshare-s3-175c"; $D = "build-muse-waveshare-s3-175c-ble-debug"

# 第一次：整顆燒（bootloader、分割表、兩個映像）
& $PY -m esptool --chip esp32s3 -p COM8 -b 921600 write-flash --flash-mode dio --flash-freq 80m --flash-size keep `
  0x0 $M/bootloader/bootloader.bin 0x10000 $M/partition_table/partition-table.bin `
  0x1d000 $M/ota_data_initial.bin 0x20000 $M/muse-gadget.bin 0x420000 $D/muse-gadget.bin

# 之後只改 debug 映像：只燒 ota_1
& $PY -m esptool --chip esp32s3 -p COM8 -b 921600 write-flash 0x420000 $D/muse-gadget.bin
```

燒完後用序列埠送 `>bootmode=debug` 切到 debug 映像。

### 4.2 App

- 用 **JDK 17**（Eclipse Adoptium）。Android Studio 內建的 JDK 25 會讓 Gradle 8.13 失敗。
- AGP 8.13、compileSdk 36、Compose BOM 2025.10.01、Kotlin 2.1。

```bash
cd android/hwgadget-debug
JAVA_HOME="C:/Program Files/Eclipse Adoptium/jdk-17.0.21.9-hotspot" ./gradlew.bat assembleDebug
adb install -r build/outputs/apk/debug/HWGadgetDebug-debug.apk
```

第一次打開 App 後，到「管线 → API keys」輸入你自己的 Gemini API key。

---

## 5. 測試工具

| 工具 | 做什麼 |
|---|---|
| `android/hwgadget-debug/tools/dsp-cli.sh --selftest` | 在 PC 上跑處理鏈的自測：降噪、共振峰下移、濁化、氣音偵測、CER。應顯示 `all passed` |
| `android/hwgadget-debug/tools/stream-test.sh` | 斷句、TTS 分段、SSE 解析 |
| `esp32/tools/mg_ble_client.py scan` | 在 PC 上用 BLE 找盒子、收 PTT 音訊。需要 bleak；Windows 上用 ziglang 編 codec |
| 序列埠監看 | 只讀不重開機（DTR/RTS 設成 False）。見[注意事項](#8-一定要注意的事) |

---

## 6. 開發歷程

| 日期 | Commit | 內容 |
|---|---|---|
| 2026-12-04 | `d1668cb` | **雙映像韌體**：Muse 放 ota_0，BLE debug 放 ota_1，用 `>bootmode` 切換。起因：先前的 gadget 版本會清掉 Muse 配對（沒有 proof key 時 GADGET_PROOF 會清除設定），所以改成兩個獨立映像，保證配對不會被動到。PC 端用 `mg_ble_client.py` 驗證 16 kHz SBC 收得到 |
| 2026-12-05 | `59722db` | **第一版 Android debug App**：連 DBG- 盒子、LC3 16 kHz、錄音存 WAV、波形、播放到不同輸出、匯出 |
| 2026-12-05 | `d74f37e` | **背景連線、自動重連、離線錄音**：NDK 原生解碼、前景服務、斷線自動重連、重連後抓回離線錄音。實測鎖屏可錄；關藍牙按兩次，再開藍牙約 3 秒重連，兩段都有抓回來 |
| 2026-12-05 | `914ec77` | **即時監聽與延遲量測**：實測盒子 + BLE 約 40 ms；FreeClip 2（A2DP）約佔整個 612 ms 迴路裡的 575 ms。耳機延遲先接受，之後再處理 |
| 2026-12-05 | `2160bb6` | **24 kHz LC3**（96 kb/s 實測通過）、盒子端麥克風選擇、按壓上限改成 120 秒 |
| 2026-12-05 | `c5cabfb` | **App 改版成對話式 AI 客戶端**：四個分頁、Gemini 分段管線和 Live 模式、串流播放、手機 TTS 備用、處理鏈、PC 測試工具 |
| 2026-12-05～07 | （本次一起提交） | **氣音識別研究**：共振峰下移（修好 24 kHz 少掉 8.7 dB 的問題）、LPC 濁化、氣音偵測、氣音提示、CER 對比和批次評測、研究報告、測試流程 |

### 氣音研究目前的結論

詳見研究報告。重點：

- **單靠訊號處理救不太回氣音的識別率**。氣音沒有聲調，處理也補不回來。
- **換一個聽得懂氣音的 ASR**，效果遠大於先把氣音轉成正常聲音（W2N）再識別。
  - 論文數字：Whisper-large-v3 在中文氣音上 CER 18.9%，用氣音資料微調後 4–7%。Seed-ASR（豆包）據報 1.58%（未核實）。
  - 中文 W2N 目前最好的成績只把 CER 從 22.9% 降到 16.9%。
- 盒子（ESP32-S3）跑不了神經網路 W2N，只能做 DSP。
- Skyted 320 這類產品靠的是「很小聲但有聲帶振動」（ULV）加上貼嘴的麥克風，不是頻譜轉換。

---

## 7. 現況與待辦

**已完成**

- 雙映像韌體、24 kHz PTT、離線錄音、背景重連
- 監聽和延遲量測
- 對話式 App（Gemini 分段和 Live）
- 處理鏈和氣音評測工具

**進行中**

- 同事依 `docs/whisper-test-procedure.html` 實測，比較三件事：處理鏈、氣音提示、換模型。濁化、氣音偵測、批次評測都還**沒有在真人氣音錄音上驗證過**。

**待辦（建議順序）**

1. 收實測數據，決定氣音偵測的門檻和預設處理鏈。
2. 加**豆包／Seed-ASR** 服務（使用者註冊後在 App 輸入 key）。之後可能再加 DeepSeek、SenseVoice。
3. 有效的 DSP 再移植到盒子上；氣音偵測可以放在盒子端。
4. **麥克風選擇**的電平問題：不管遮住哪一顆，兩個 slot 都一樣大聲。可能是 ES7210 兩路其實接到同一顆麥克風，也可能是測的時候沒遮對位置。目前暫停。
5. **耳機延遲，以及盒子能不能直接連耳機**：
   - **為什麼現在要經過手機**：ESP32-S3 的藍牙只有 BLE 5.0，硬體上沒有傳統藍牙（BR/EDR）。
     - 一般藍牙耳機播音樂用 **A2DP**、通話用 **HFP**，兩者都是傳統藍牙，所以盒子做不到。Espressif 只有初代 ESP32 有傳統藍牙。
     - 用 BLE 傳聲音的標準是 **LE Audio**（LC3 加 isochronous 通道 CIS/BIS），需要 BLE 5.2 以上，耳機也要支援。S3 的控制器沒有 isochronous 通道，ESP-IDF 在 S3 上也沒有 LE Audio。
     - 盒子送到手機的 LC3 走的是一般 BLE 資料通道（musegadgets 私有協定），由 App 解碼，耳機不認得這個協定。
   - **現在的路線**：盒子 → BLE → 手機解碼 → A2DP → 耳機。盒子加 BLE 約 40 ms；A2DP 耳機約 575 ms，是延遲的大頭。
   - **可以改善的方向**：
     - 手機端：開耳機的低延遲模式，或換 codec。
     - 有線耳機或盒子端監聽：延遲最低，也最簡單。
     - 加一顆有傳統藍牙的晶片（初代 ESP32 或藍牙音訊模組），讓它當 A2DP 音源。但 A2DP 本身就有 150–300 ms 以上的延遲。
     - 換成支援 LE Audio 的藍牙晶片，同時用 LE Audio 耳機。延遲可以壓低，但兩端都要換。Espressif 新晶片的 LE Audio 支援程度要先查最新資料。
6. **在盒子上做監聽和降噪（外接 USB 音訊 dongle）**：讓監聽不再經過手機。ASR 和 LLM 仍然走 BLE 給手機，之後再考慮讓盒子開 Wi-Fi 直接上網。
   - **架構**：麥克風 24 kHz 分成兩路。
     - 監聽：降噪、AGC、限幅 → 重取樣到 48 kHz → USB 音效卡（UAC）→ dongle → 耳機。
     - 送手機：原始或輕處理 → LC3 → BLE → 手機（跟現在一樣）。一般降噪會把氣音壓掉，所以兩路要分開。
   - **dongle 怎麼選**：
     - 插電腦會被認成「USB 音效卡」的 dongle 才能用。盒子只送 PCM，無線部分由 dongle 自己處理。
     - 首選 2.4G 低延遲耳機附的 dongle，延遲約 20–40 ms，但只能配它自己那副耳機。
     - 藍牙發射 dongle 也可以，但延遲看耳機的 codec，要有 aptX LL 或 LE Audio 才低。
     - **華為星閃耳機目前做不到**：沒有第三方的星閃音訊 dongle，星閃音訊只支援華為手機和鴻蒙電腦。
   - **USB 主機驅動**：
     - UAC 1.0 用 Espressif 的 `usb_stream`，最高 48 kHz 16 bit 雙聲道。
     - UAC 2.0 用 `usb_host_uac2`。
   - **1.75C 電路圖查過的結果**：
     - USB-C 的 D+/D- 接到 GPIO19/20（原生 USB），可以切成主機模式。
     - 板子沒辦法給 dongle 供電：CC1、CC2 各接 5.1 kΩ 到地，只能當被供電端；VBUS 只接到 AXP2101 的充電輸入，沒有往外輸出 5 V 的升壓。
     - 原型做法：用支援 **PD 充電直通**的 USB-C hub，同時給盒子充電、給 dongle 供電。
     - 正式版做法：加 3.7 V 升 5 V 的升壓和限流電路，另外接一個 USB 母座。
   - **代價**：切成 USB 主機後，就不能再用 USB 燒錄或看 log（原生 USB 和 USB-Serial-JTAG 共用同一個 PHY）。
     - 要在背面測試點 TP5/TP6（U0RXD/U0TXD）和 GND 焊線，接 3.3 V 的 USB 轉 UART 模組。
     - 燒錄改走 UART0 加 BOOT 鍵。
     - `>bootmode` 這些序列埠指令也要改成 UART0 也能用。
   - **降噪**：
     - 先把 App 的處理鏈（高通、頻譜降噪、AGC、限幅）移植成 C，用 esp-dsp 做 FFT，維持 24 kHz。
     - 之後再和 ESP-SR AFE 比較（只支援 16 kHz）。
     - ES7210 的 MIC3 接的是喇叭輸出的回授訊號，用盒子喇叭時可以拿來做回音消除。
   - **控制**：沿用 `box.<module> <value>` 文字指令，在 App 的「设备」頁開關監聽和降噪、調音量。
   - **延遲目標**：盒子端 10–20 ms，加 2.4G dongle 後總延遲在 50 ms 以下。現在經手機和 A2DP 約 612 ms。
   - **要準備的東西**：PD 充電直通 USB-C hub、附 USB dongle 的 2.4G 低延遲耳機、USB 轉 UART 模組。
   - **步驟**：
     1. 讓 dongle 能被認到、能播測試音。
     2. 監聽原始聲音，在盒子上量延遲。
     3. 加上移植過來的降噪。
     4. 在盒子的螢幕和 App 加上開關。
   - **一起查**：MIC3 是回授訊號這件事，可能和第 4 項「兩顆麥克風電平一樣」有關，要確認 ES7210 的通道對應。
7. 離線方案：用 AISHELL6-Whisper 微調 SenseVoice-Small 或 Whisper-small，放到手機上跑（需要 GPU 機器做微調）。
8. （可選）在盒子的設定 UI 加映像切換，不必再靠序列埠。

---

## 8. 一定要注意的事

- **Muse 配對一定要保留**。debug 映像絕對不能讀寫 Muse 的設定。改 `app.c`、`ble_server.c`、`muse_gadget_ble` 時要特別小心，並且一定要測切回 Muse 之後還能用。
- **不要用序列埠腳本反覆重開盒子**。短時間內連續 3 次開機會觸發 boot guard，盒子會進 ROM 下載模式。看序列埠輸出時打開埠但不要拉 DTR/RTS。
- **debug 映像任何手機都連得上**，只能在開發時用，不能出貨。
- **API key 不進倉庫、不寫日誌、不放 URL**。序列埠輸出裡的 `mgst_` SDK token 貼出來之前要先遮掉。
- 手機和盒子不能同時插在同一台電腦的 USB 上，要輪流插。
- **Git**：只推到自己的 remote `mine`（`kelvin820/HW-Gadget`）。`origin` 是 Meta 的倉庫，已經停用推送。開發分支是 `ble-debug-mode`。

---

## 9. 檔案地圖

```
.github/README.md                    ← 本檔（HW-Gadget 說明）
AGENTS.md                            ← 給 AI coding agent 的工作守則
esp32/
  main/boot_mode.c/.h                ← >bootmode 切換
  main/app.c                         ← run_ble_debug()
  devices/sdkconfig.muse-ble-debug   ← debug 映像的設定
  components/muse/muse_audio.c       ← 24 kHz 匯流排、麥克風選擇
  components/muse_gadget_ble/        ← debug 映像的 BLE 調整
android/hwgadget-debug/
  src/com/hwgadget/debug/
    MainActivity.kt                  ← 四個分頁
    Hub.kt  GadgetBle.kt  GadgetService.kt  Mg.kt   ← 連線、協定、錄音
    Capture.kt  Codec.kt  jni/mgcodec.c             ← 解碼、WAV
    Talk.kt  Ai.kt  Gemini.kt  Live.kt  AndroidTts.kt  Sentences.kt  Sse.kt  Stream.kt  Player.kt
                                                    ← 對話管線
    Dsp.kt  Cer.kt                                  ← 處理鏈、氣音偵測、CER
    ChatScreen / PipelineScreen / LabScreen / DeviceScreen.kt  UiKit.kt  WaveView.kt
    Monitor.kt  Latency.kt  PhoneMic.kt
  tools/                             ← PC 端自測
  docs/                              ← 研究報告、測試流程
```

其他資料夾（`linux/`、`zephyr/`、`ios/`、`portable/`、`xplat/`、`protocols/`…）都是 Meta 原本的 SDK，我們沒有改。BLE 協定的細節看 [`protocols/`](../protocols)。
