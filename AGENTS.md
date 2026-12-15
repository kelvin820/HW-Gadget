# AGENTS.md — HW-Gadget

Working rules for AI coding agents (Claude Code, Codex, Cursor…) and people in this repo. Read the human overview
first: [`.github/README.md`](.github/README.md) (Traditional Chinese). This file is the short, strict version.

## What this repo is

A fork of Meta's `facebookincubator/muse-gadget-sdk`. HW-Gadget adds two things on top:

1. **A BLE debug firmware image** for the Waveshare ESP32-S3-Touch-AMOLED-1.75C. It sits in OTA slot `ota_1`
   (`0x420000`) beside the standard Muse image in `ota_0`. `>bootmode=debug|muse|switch` on the serial console
   switches between them. The debug image sends push-to-talk audio (LC3 16/24 kHz, SBC) over musegadgets BLE to
   any central, and never touches Wi-Fi or the Muse setup.
2. **The HW-Gadget Android app** in `android/hwgadget-debug`. It is a conversation-first developer client: box PTT →
   optional DSP chain → ASR → LLM → TTS → earbuds. It has four tabs: 对话 / 管线 / 实验 / 设备.

The current research focus is the ASR accuracy of **whispered Mandarin**. See
`android/hwgadget-debug/docs/whisper-asr-report.md`.

## Scope: what you may change

- **Ours, change freely:** `android/hwgadget-debug/**`, `android/w2n-demo/**` (W2N Demo, a separate app: its own
  package and code, not part of HW-Gadget), `esp32/main/boot_mode.*`,
  `esp32/devices/sdkconfig.muse-ble-debug`, `.github/README.md`, this file.
- **Meta's, but we patched them:** keep diffs small and behind `CONFIG_MUSE_BLE_DEBUG_IMAGE` (or the 1.75C board
  check), so the Muse image behaves exactly as upstream. The full list of files is in `.github/README.md` §2.3.
- **Meta's, do not edit:** everything else, including the root `README.md`, other `AGENTS.md` files, `linux/`,
  `zephyr/`, `ios/`, `portable/`, `xplat/` (we only compile `xplat/libsbc` and `xplat/liblc3` from the app's NDK
  build), `protocols/`, `skills/`, `web-flasher/` and `.github/workflows/`. If you think one needs a change, ask
  first.

## Hard rules

- **The Muse pairing must survive.** The debug image must never read, write or clear the Muse setup or proof
  keys. After any change to `app.c`, `ble_server.c` or `components/muse_gadget_ble`, test this round trip:
  `>bootmode=debug`, then `>bootmode=muse`, then check that Muse still connects.
- **Don't reset the box repeatedly from scripts.** Three short boots trip the boot guard into ROM download mode.
  Open the serial port with DTR and RTS low (`dtr=False, rts=False`) to read logs without resetting.
- **Secrets:**
  - Never type, store, print or commit API keys. Users enter them in the app (管线 → API keys). The app keeps them
    in private prefs and sends them only in headers.
  - Never put a key in a URL or a log.
  - Redact `mgst_…` SDK tokens in any serial output you show.
- **The debug image is open to any BLE central.** It is for development only. Never make it the default or ship it.
- **Git:**
  - Commit or push only when the user asks.
  - Push only to remote `mine` (`kelvin820/HW-Gadget`). `origin` (Meta) has push disabled; keep it that way.
  - The working branch is `ble-debug-mode`.
  - Author: `kelvin820 <kelvin820@users.noreply.github.com>`.
- **Hardware-facing changes** (firmware, audio formats) are committed only after they are tested on the real board
  and phone. Say plainly what was and wasn't tested.

## Build and test

### Firmware (Windows, ESP-IDF v6.0.3)

- **Path setup:** the repo path contains a space, so build through a junction: `C:\esp\muse` points to the repo
  root.
- **Shell setup:** in PowerShell, run `Set-ExecutionPolicy -Scope Process Bypass`, put Python 3.12 on `PATH`, then
  `. C:\esp\esp-idf-v6.0.3\export.ps1`.
- **Overlay chain:** `sdkconfig.defaults;devices/sdkconfig.muse;devices/sdkconfig.muse-waveshare-s3-175c`.
  - Add `C:/esp/sdkconfig.local-cjk` (`CONFIG_MUSE_CJK_FONT=y`, kept outside the repo) for Chinese captions.
  - The debug image also appends `devices/sdkconfig.muse-ble-debug`.
- **Build directories:** `build-muse-waveshare-s3-175c` (Muse) and `build-muse-waveshare-s3-175c-ble-debug`.
  After editing the debug overlay, delete `build-…-ble-debug/sdkconfig` first.
- **Flash only the debug slot:** `python -m esptool --chip esp32s3 -p COM8 -b 921600 write-flash 0x420000
  build-muse-waveshare-s3-175c-ble-debug/muse-gadget.bin`.
- The full commands, including a first-time full flash, are in `.github/README.md` §4.1.

### App (`android/hwgadget-debug`)

- **JDK 17** (Eclipse Adoptium). Android Studio's JDK 25 breaks Gradle 8.13.
- `JAVA_HOME=".../jdk-17..." ./gradlew.bat assembleDebug -q`, then
  `adb install -r build/outputs/apk/debug/HWGadgetDebug-debug.apk`.
- **PC tests, run them before saying DSP or text code works:**
  - `sh tools/dsp-cli.sh --selftest` must print `all passed`. It covers the noise suppressor, formant shift,
    LPC voicing, whisper detection and CER.
  - `sh tools/stream-test.sh` covers the sentence splitter, TTS chunking and SSE parsing.
  - When you add a DSP block, add a self-test case in `tools/DspCli.kt`.
- The phone and the box can't both be on the same PC's USB; they take turns.

## Code conventions (app)

- **Language and UI:** Kotlin and Jetpack Compose (Material 3). UI strings are **Simplified Chinese**; code
  comments are English and say *why*, briefly.
- **Where things live:**
  - `Hub` owns the BLE link, recordings and settings. Screens only observe it.
  - `GadgetService` keeps the link alive while the phone is locked.
- **AI providers:**
  - Implement `AsrEngine`, `LlmEngine` and `TtsEngine` in `Ai.kt`, and register them in `Ai.providers`.
  - Settings live in `AiConfig`. A new field needs a default, a `toJson` entry, and a named-argument `fromJson`
    read.
- **DSP:**
  - `Dsp.kt` blocks run in a fixed order: hpf → ns → voicer → fshift → shelf → agc → lim.
  - `DspSettings.encode` and `decode` are versioned by field count. Append new fields; keep `decode` accepting
    older lengths.
- **Escaping pitfall:** don't edit Kotlin through shell heredocs or Python string replacement. They turn `"\n"`
  into a real newline and break the build. Use a proper file-edit tool.
- **Whisper detection:** `Dsp.voicedShare` counts the share of speech frames with pitch. Under 0.25, with at least
  20 frames, counts as whisper. `Ai.asrPrompt` decides from the **raw** take, before any processing.
- **Scoring:** CER (`Cer.kt`, and `cer()` in `LabScreen.kt`) folds Traditional to Simplified with ICU before
  scoring.

## Code conventions (firmware)

- Follow the surrounding ESP-IDF C style and keep Meta's license headers.
- Debug-only behaviour goes behind `#if CONFIG_MUSE_BLE_DEBUG_IMAGE`.
- Settings go in `devices/sdkconfig.muse-ble-debug`, each with a comment saying why.
- `MUSE_AUDIO_RATE` stays 16 kHz for the API. The 1.75C debug image runs the bus at 24 kHz
  (`MUSE_AUDIO_BUS_RATE`) and resamples at the edges.
- **Box text controls** go over the Nordic UART as `box.<module> <value>`, with `box?` returning the state. These
  open reads exist only on the debug image.

## Commit messages

- Imperative subject, prefixed by area: `Debug image: …`, `HW-Gadget app: …`, `Docs: …`.
- The body is bullets saying what changed and how it was tested on hardware.
- End with the co-author line the user's agent setup requires, if any.
