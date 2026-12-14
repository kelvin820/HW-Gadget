/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* ESP-SR mic processing in the BLE debug image (CONFIG_MUSE_BLE_DEBUG_AFE):
 * its echo canceller (esp_aec.h) and WebRTC noise suppression (esp_ns.h), used
 * directly rather than through the AFE wrapper, which links the esp-dl
 * network engine (about 1.2 MB) even when no model runs. No VAD and no wake
 * word: the talk button starts each turn. 16 kHz only.
 *
 * For now a probe: muse_afe_probe() creates both, runs 2 s of low noise
 * through them in its own task and logs, under the "mg.afe" tag (so the
 * Nordic UART carries it to the app too), one line:
 *   afe {"fmt":"MMR","mode":"low","mics":2,"aec_chunk":..,"int_kb":..,"psram_kb":..,
 *        "int_free_kb":..,"int_largest_kb":..,"int_min_kb":..,"aec_us":..,"ns_us":..,
 *        "aec_cpu_pct":..,"ns_cpu_pct":..,"leak_int":..,"leak_psram":..}
 * The CPU figures are one core's share: processing time over the audio's length.
 *
 * input_format: ESP-SR's letters, M a mic and R the speaker reference: "MR"
 * or "MMR"; NULL or "" for "MMR" (the 1.43C's two mics and its ES7210 MIC3
 * loopback). high: the AEC's VOIP_HIGH_PERF mode and aggressive NS instead of
 * VOIP_LOW_COST and medium.
 * Returns false when a probe is already running or its task can't start. */
bool muse_afe_probe(const char *input_format, bool high);

/* ---- In the capture path (muse_audio.c) ----
 *
 * What runs on push-to-talk captures (muse_audio_read's 16 kHz output, in
 * place, about 28 ms later): off, noise suppression alone, or echo
 * cancellation then noise suppression. RAM only; every boot starts at
 * MUSE_AFE_OFF (2026-12-11: raw audio is best for ASR; the app turns NS on
 * for calls). Any task; the next read applies it. The echo canceller needs
 * the speaker's samples at the mic's rate, so on a board whose bus runs
 * faster (MUSE_AUDIO_WIDE) MUSE_AFE_ON runs noise suppression alone; there
 * the bus-rate signal (muse_audio_wide_get, 24 kHz captures) is never
 * processed. */
typedef enum {
    MUSE_AFE_OFF = 0,
    MUSE_AFE_NS = 1,
    MUSE_AFE_ON = 2,   /* echo cancellation + noise suppression */
} muse_afe_mode_t;

void muse_afe_set_mode(muse_afe_mode_t mode);
muse_afe_mode_t muse_afe_mode(void);
const char *muse_afe_mode_name(muse_afe_mode_t mode);

/* The voice task, around its idle reads (no press held: the settings meter, nothing kept): true makes the reads
 * pass through unprocessed and stops feeding the echo reference, so idle costs no CPU; false again before reads
 * that are kept. The next processed read starts afresh. */
void muse_afe_idle(bool idle);

/* muse_audio_read's reading task: n samples of 16 kHz mic audio, processed in place (the same number out, a fixed
 * delay behind). */
void muse_afe_process(int16_t *mono, size_t n);

/* muse_audio_write_chained's: n 16 kHz samples just queued to the speaker's DMA (zeros if mute): the echo reference. */
void muse_afe_ref(const int16_t *mono, size_t n, bool mute);

/* Logs the state under "mg.afe", short enough for the Nordic UART:
 *   afe mode=on aec=1 ns=1 frames=.. under=.. ref_db=.. erle_db=..
 * erle_db: how much quieter the echo canceller made the mic while the speaker played (the last 2 s with a reference
 * above -50 dBFS), or - when it hasn't played. */
void muse_afe_log_state(void);

/* Plays speech-like noise bursts (-18 dBFS, 4 per second) for 3 s per pass while capturing through muse_audio_read,
 * with captures off, NS alone, and AEC + NS, then restores the mode. Logs one line per pass:
 *   afe echo <mode>: mic_db=.. (the last 2 s) [erle_db=..]
 * The voice task only (muse_voice_request_afe_echo), the codecs open; fed() each 20 ms: its watchdog. */
void muse_afe_echo_test(void (*fed)(void));

/* The echo canceller's ESP-SR mode by name: voip_low (the default: ~23 dB less echo, but nothing above 4 kHz),
 * sr_low / sr_high (keep 4-8 kHz, only 1-4 dB less echo); not voip_high. From the next capture. False: no such
 * mode. RAM only. It runs only while the speaker plays and 0.3 s after; the rest of the time captures get noise
 * suppression alone, full band. */
bool muse_afe_set_aec_mode(const char *name);
const char *muse_afe_aec_mode_name(int mode);

/* Each AEC mode on 2 s of white noise, offline (no audio): how much passes below and above 4 kHz, with a silent
 * reference and with an unrelated one. Logs "afe band <mode> ref=<0|1>: below4k .. dB, above4k .. dB". */
bool muse_afe_band_test(void);

/* ---- The noise suppression engine (2026-12-11) ----
 *
 * MUSE_AFE_NS / MUSE_AFE_ON's noise suppression: "webrtc" (ESP-SR's WebRTC NS, 10 ms frames, no model) or "nsnet"
 * (ESP-SR NSNet2, a neural model read from the "model" partition; only where that partition holds it, the 1.43C
 * A/B layout). From the next capture; RAM only, every boot starts at webrtc. False: no such engine, or nsnet's model
 * isn't there (the engine stays as it was). */
bool muse_afe_set_ns_engine(const char *name);
const char *muse_afe_ns_engine_name(void);

/* How much of the suppressed signal goes out, 0-100 % (100: all; 50: half suppressed, half the input lined up
 * with it, so no more than about 6 dB comes off anything): NSNet2 has no strength setting of its own, so this is
 * its knob (WebRTC's too). From the next frame. */
void muse_afe_set_ns_mix(int percent);
int muse_afe_ns_mix(void);

/* Offline (no audio, no capture running): a gliding harmonic signal with a speech-like envelope through the engine
 * in use, its delay found by cross-correlation; the mix lines the input up by it. Logs
 *   afe nslag <engine>: lag=<samples> (<ms> ms) corr=.. us_per_frame=.. cpu_pct=.. psram_used=..K int_used=..K
 * False: a capture or another test is running. */
bool muse_afe_ns_lag_test(void);

/* ---- Serial replay (2026-12-14): recorded takes through the capture path's own processing ----
 *
 * The wired console's ">afe.rp ..." lines (muse_input.c), for comparing the noise suppressors on one recording:
 *   begin <off|webrtc|nsnet> [mix]  takes over the processing state (live captures pass through unprocessed until
 *                                   end), set up as a capture's start; answers
 *                                   "@afe.rp ready eng=.. mix=.. lag=<samples> chunk=.."
 *   d <base64 16 kHz s16le>         up to 320 samples through it, as a live read; answers "@afe.rp o <base64>"
 *   end                             restores the mode, engine and mix; answers "@afe.rp done under=.."
 * The output runs lag samples behind the input: feed lag samples of silence after the take and drop the first lag.
 * Errors answer "@afe.rp err <why>". Written to the USB port alone (not the log), so nothing goes to the Nordic UART. */
void muse_afe_replay_line(const char *arg);
