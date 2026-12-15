# W2N Demo

耳語 → 你的聲音，在手機上跑。和 HW-Gadget 分開的獨立 APP（套件名 `com.w2n.demo`，兩個可以同時裝）。

- **輸入**：盒子（按住盒子按鈕，LC3 經 BLE）／手機麥克風／耳機麥克風（有插有線耳機用有線，否則藍牙耳機的通話麥克風）
- **輸出**：原始耳語／模型轉換／A/B 對比（先原始、停 0.4 秒、再轉換），可選播放裝置（藍牙耳機等）
- **模型**：MeanVC2 40ms，內容編碼器為 c3（AISHELL6 全量重訓 3003 步），目標聲音是 free.wav 的說話人向量。
  手機上用 ONNX Runtime 1.32 執行（CPU）。
- **即時串流輸出**（開關）：按著說話時轉換後的聲音一路出來，給戴耳機的人聽；手機上輸出比輸入晚約 0.32 秒（不含藍牙耳機）。關掉則放開後整句轉換。
- **連線盒子**（開關）：關掉就放開盒子、不自動重連，讓其他 APP／測試使用。
- **目標聲音／聲紋預錄**：「錄製新聲紋」後用平常聲音唸畫面上的短文（可分幾次按，累積約 25 秒說話），手機上算出聲紋（256 維說話人向量，聲紋模型 `spk_enc.onnx` 388 MB，只在錄聲紋時載入），之後轉換就變成那個人的聲音；可存多個、隨時切換。模型本身不用重訓。
- 收音時整個畫面有紅框（收到聲音）／橘框（按著但還沒收到）。

> 和 HW-Gadget APP（`android/hwgadget-debug`）是兩個獨立的 APP，程式不共用，只是同放在這個 repo 的 `android/` 底下。`jni/CMakeLists.txt` 從 `../../../xplat` 編 LC3／SBC 解碼器。`model-export/` 是模型匯出腳本的副本。

## 安裝

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot"
.\gradlew.bat assembleDebug
adb install -r build\outputs\apk\debug\W2NDemo-debug.apk
```

先打開 APP 一次（Android 才會建立它的檔案資料夾），再推模型（約 185 MB），然後在 APP 裡按「更多設定 → 重新載入模型」：

```powershell
.\tools\push-models.ps1
```

## 模型匯出與驗證（電腦）

- `w2n/meanvc2/export/export_onnx.py`：c3 → `export/w2n_c3/`（frontend / asr / dit / vocoder 四個 ONNX + spk.bin + meta.json）
- `w2n/meanvc2/export/verify_onnx.py`：ONNX 鏈 vs PyTorch 鏈，誤差 < 0.3%
- `tools/engine-test.sh`：在電腦 JVM 上跑 APP 的 `W2nEngine.kt`，和 Python 參考比對（誤差 ≈ 0.1%，PASS）

## 檔案

| 檔案 | 作用 |
|---|---|
| `W2nEngine.kt` | 模型推論（verify_onnx.py 的逐行移植） |
| `Demo.kt` | 流程：輸入 → 錄音 → 轉換 → 播放；設定 |
| `MainActivity.kt` | 單一畫面 UI |
| `GadgetBle.kt` `Mg.kt` `Codec.kt` `Capture.kt` `Boards.kt` `PhoneMic.kt` `Player.kt` | 從 HW-Gadget 複製（只改 package） |
| `jni/` | LC3/SBC 解碼（xplat），JNI 名稱改為 `com_w2n_demo` |
