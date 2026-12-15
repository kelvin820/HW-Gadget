# 模型匯出腳本（副本）

這三支腳本的工作副本在 `w2n/meanvc2/export/`，要在 `w2n/meanvc2` 目錄、用它的 `.venv` 執行（它們 import MeanVC2 的程式碼並讀 `ckpts/`）。這裡存一份，讓 APP 用的模型能重現。改了那邊記得複製過來。

- `export_onnx.py`：把 c3 模型匯出成 frontend / asr / dit / vocoder 四個 ONNX，加上 spk.bin、meta.json，輸出到 `export/w2n_c3/`。
- `verify_onnx.py`：ONNX 與 PyTorch 逐句比對，並產生 `tools/engine-test.sh` 用的 JVM 參考檔。
- `stream_ref.py`：串流版的參考實作（Kotlin `W2nEngine.Stream` 照它寫），並比較串流與整句的差異。
- `export_spk.py`：把聲紋模型（WavLM-large + ECAPA）匯出成 `spk_enc.onnx`（只量化 MatMul、per-channel int8，和 fp32 的 cos ≥ 0.999；全部量化會掉到 0.69–0.95）。
