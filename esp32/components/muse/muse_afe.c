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

#include "muse_afe.h"

#include <math.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>

#include "esp_aec.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_ns.h"
#include "esp_nsn_iface.h"
#include "esp_nsn_models.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/idf_additions.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "model_path.h"
#include "muse_audio.h"
#include "muse_console.h"

/* "mg." tags are mirrored to the Nordic UART, so the app sees the result too. */
static const char *TAG = "mg.afe";

/* ESP-SR's own AEC and WebRTC NS, not its AFE wrapper: the wrapper links
 * esp-dl (about 1.2 MB with what it pulls in) even with no model in use, and
 * an 8 MB board's app slot has no room for it. */
#define RATE 16000
#define NS_MS 10                        /* WebRTC NS frames: 10, 20 or 30 ms */
#define NS_N (RATE * NS_MS / 1000)
#define PROBE_SECONDS 2
#define PROBE_STACK 8192

static atomic_bool s_running;

typedef struct {
    char fmt[8];
    bool high;
} probe_arg_t;

static size_t int_free(void) { return heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT); }
static size_t ram_free(void) { return heap_caps_get_free_size(MALLOC_CAP_SPIRAM); }

static void probe_task(void *p)
{
    probe_arg_t arg = *(probe_arg_t *)p;
    heap_caps_free(p);
    int mics = 0, refs = 0;
    for (const char *c = arg.fmt; *c; c++) {
        mics += *c == 'M';
        refs += *c == 'R';
    }
    if (mics < 1 || mics > 2 || refs != 1) {
        ESP_LOGE(TAG, "afe {\"error\":\"format\",\"fmt\":\"%s\"}", arg.fmt);
        goto done;
    }
    size_t int0 = int_free(), ram0 = ram_free();
    aec_handle_t *aec = aec_create(RATE, 4, mics, arg.high ? AEC_MODE_VOIP_HIGH_PERF : AEC_MODE_VOIP_LOW_COST);
    ns_handle_t ns = aec ? ns_pro_create(NS_MS, arg.high ? 2 : 1, RATE) : NULL;
    if (!aec || !ns) {
        ESP_LOGE(TAG, "afe {\"error\":\"%s\",\"int_free_kb\":%u}", aec ? "ns" : "aec", (unsigned)(int_free() / 1024));
        if (aec) aec_destroy(aec);
        goto done;
    }
    size_t int1 = int_free(), ram1 = ram_free();
    int n = aec_get_chunksize(aec);   /* samples per channel per AEC frame */
    int16_t *mic = heap_caps_aligned_calloc(16, (size_t)n * mics, sizeof(int16_t), MALLOC_CAP_SPIRAM);
    int16_t *ref = heap_caps_aligned_calloc(16, (size_t)n, sizeof(int16_t), MALLOC_CAP_SPIRAM);
    int16_t *out = heap_caps_aligned_calloc(16, (size_t)n * mics, sizeof(int16_t), MALLOC_CAP_SPIRAM);
    int16_t ns_in[NS_N], ns_out[NS_N];
    int64_t aec_us = 0, ns_us = 0;
    int frames = 0, ns_frames = 0;
    if (mic && ref && out && n > 0) {
        /* Silence costs the same as speech here: both run every stage. A little noise
         * anyway, so nothing takes a shortcut on an all-zero frame. */
        uint32_t seed = 1;
        frames = PROBE_SECONDS * RATE / n;
        for (int f = 0; f < frames; f++) {
            for (int i = 0; i < n * mics; i++) mic[i] = (int16_t)(((seed = seed * 1103515245u + 12345u) >> 20) & 0x3f) - 32;
            for (int i = 0; i < n; i++) ref[i] = (int16_t)(((seed = seed * 1103515245u + 12345u) >> 20) & 0x3f) - 32;
            int64_t t0 = esp_timer_get_time();
            aec_process(aec, mic, ref, out);
            int64_t t1 = esp_timer_get_time();
            aec_us += t1 - t0;
            /* NS on the first channel (two mics: averaged first, in the real path), 10 ms at a time. */
            for (int k = 0; k + NS_N <= n; k += NS_N) {
                memcpy(ns_in, out + k, sizeof(ns_in));
                int64_t t2 = esp_timer_get_time();
                ns_process(ns, ns_in, ns_out);
                ns_us += esp_timer_get_time() - t2;
                ns_frames++;
            }
        }
    }
    size_t int_min = heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    size_t int_big = heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    heap_caps_free(mic);
    heap_caps_free(ref);
    heap_caps_free(out);
    ns_destroy(ns);
    aec_destroy(aec);

    /* CPU share of one core: processing time over the audio's own length. */
    int64_t audio_us = (int64_t)frames * n * 1000000 / RATE;
    unsigned aec10 = audio_us ? (unsigned)(aec_us * 1000 / audio_us) : 0;
    unsigned ns10 = audio_us ? (unsigned)(ns_us * 1000 / audio_us) : 0;
    ESP_LOGI(TAG,
             "afe {\"fmt\":\"%s\",\"mode\":\"%s\",\"mics\":%d,\"aec_chunk\":%d,"
             "\"int_kb\":%d,\"psram_kb\":%d,\"int_free_kb\":%u,\"int_largest_kb\":%u,\"int_min_kb\":%u,"
             "\"aec_us\":%u,\"ns_us\":%u,\"aec_cpu_pct\":%u.%u,\"ns_cpu_pct\":%u.%u,"
             "\"leak_int\":%d,\"leak_psram\":%d}",
             arg.fmt, arg.high ? "high" : "low", mics, n,
             (int)((int)int0 - (int)int1) / 1024, (int)((int)ram0 - (int)ram1) / 1024,
             (unsigned)(int1 / 1024), (unsigned)(int_big / 1024), (unsigned)(int_min / 1024),
             frames ? (unsigned)(aec_us / frames) : 0, ns_frames ? (unsigned)(ns_us / ns_frames) : 0,
             aec10 / 10, aec10 % 10, ns10 / 10, ns10 % 10,
             (int)int0 - (int)int_free(), (int)ram0 - (int)ram_free());
done:
    atomic_store(&s_running, false);
    vTaskDeleteWithCaps(NULL);
}

bool muse_afe_probe(const char *input_format, bool high)
{
    if (atomic_exchange(&s_running, true)) {
        ESP_LOGW(TAG, "afe probe already running");
        return false;
    }
    probe_arg_t *arg = heap_caps_calloc(1, sizeof(*arg), MALLOC_CAP_SPIRAM);
    if (!arg) {
        atomic_store(&s_running, false);
        return false;
    }
    snprintf(arg->fmt, sizeof(arg->fmt), "%s", input_format && *input_format ? input_format : "MMR");
    arg->high = high;
    /* Stack in PSRAM: internal RAM is what the probe measures, and what the 1.43C lacks. */
    if (xTaskCreatePinnedToCoreWithCaps(probe_task, "afe_probe", PROBE_STACK, arg, 3, NULL, 1,
                                        MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) != pdPASS) {
        heap_caps_free(arg);
        atomic_store(&s_running, false);
        ESP_LOGE(TAG, "afe probe: no memory for its task");
        return false;
    }
    return true;
}

/* ---------------- In the capture path ---------------- */

_Static_assert(MUSE_AUDIO_RATE == RATE, "ESP-SR's AEC and NS run at 16 kHz");

/* The canceller's frame: aec_get_chunksize(), 256 for the VOIP modes and 512 for the SR ones (feeding an SR mode
 * 256 overran its buffers: the band test's crashes, 2026-12-10). s_aec_n is the one in use (256 with NS alone). */
#define AEC_MAX 512
static int s_aec_n = 256;
#define AEC_N s_aec_n
/* The noise suppressor's frame: NS_N (WebRTC, 10 ms) or NSNet2's chunk (nsnet: its get_samp_chunksize). */
#define NS_MAX 512
static int s_ns_n = NS_N;
/* Output delay: enough that a frame's worth of AEC (AEC_N - 1 short at worst) and NS (s_ns_n - 1) always leaves n
 * out: 28 ms with WebRTC NS at 256 (as before), more with NSNet2's longer frames. */
#define LATENCY (s_aec_n + s_ns_n + 32)
#define IN_CAP (AEC_MAX + MUSE_AUDIO_CHUNK)
#define NSQ_CAP (AEC_MAX + NS_MAX)
#define OUT_CAP (AEC_MAX + NS_MAX + 32 + AEC_MAX + NS_MAX + MUSE_AUDIO_CHUNK)
/* The speaker samples queued and not yet paired with mic audio. Writes block on the DMA, so while captures run the
 * queue holds about what the DMA does (~30 ms); between captures it would fill with old audio, so a capture's
 * start keeps only the newest REF_KEEP. */
#define REF_CAP 2048
#define REF_KEEP 480
#define GAP_US 200000    /* reads this far apart: a new capture, start afresh */

/* Off at boot (2026-12-11): the ASR path wants the raw mic (no NS ever lowered Gemini's CER on the corpus); the
 * app turns NS on for calls, where a person listens. */
static atomic_int s_mode_req = MUSE_AFE_OFF;
/* The AEC mode (esp_aec.h aec_mode_t), asked from any task; the reading task recreates the canceller for it. */
/* VOIP_LOW_COST: box.afe echo on the 1.43C (2026-12-10) left -57.8 dB of a -35 dB echo (SR_HIGH_PERF -38.9,
 * SR_LOW_COST -36.0), but it takes 18-21 dB off 4-8 kHz (box.afe band), where the SR modes keep it. So it runs
 * only while the speaker plays and HOLD_FRAMES after: a barge-in's capture loses its highs for that tail only. */
static atomic_int s_aec_mode_req = AEC_MODE_VOIP_LOW_COST;
static int s_aec_mode = AEC_MODE_VOIP_LOW_COST;   /* what s_aec was made with */
/* The canceller runs only while the speaker plays and HOLD_FRAMES after (its echo tail): otherwise its output
 * would cost the captures their highs (VOIP_LOW_COST keeps nothing above 4 kHz) for no echo to remove. */
#define HOLD_FRAMES (RATE * 3 / 10 / s_aec_n)   /* 0.3 s of frames: the speaker's DMA (~70 ms) and room echo */
#define REF_ON_DB (-50.0f)
static int s_hold;                     /* frames the canceller still runs */
static bool s_aec_used;                /* the last frame's output was (partly) the canceller's */
static uint32_t s_aec_frames;          /* frames the canceller ran (muse_afe_log_state) */

/* The noise suppression engine (muse_afe_set_ns_engine): asked from any task, applied by the reading task. NSNet2
 * is made once (a loader task, so a capture never waits on it) and kept. */
enum { NS_WEBRTC = 0, NS_NSNET = 1 };
static const char *const s_ns_names[] = { "webrtc", "nsnet" };
static atomic_int s_ns_eng_req = NS_WEBRTC;
static int s_ns_eng = NS_WEBRTC;                 /* what the reading task runs */
static const esp_nsn_iface_t *s_nsn_if;
static esp_nsn_data_t *volatile s_nsn;           /* set once by the loader */
static atomic_bool s_nsn_loading;
static bool s_nsn_failed;
static atomic_int s_ns_mix = 100;                /* % of the suppressed signal in the output */
/* Each engine's delay, input to output (box.afe nslag measures it): the dry input is lined up by it for the mix. */
/* Measured on the 1.43C with box.afe nslag (2026-12-11): WebRTC 96 samples (6 ms), NSNet2 512 (32 ms, one frame). */
static int s_ns_lag[2] = { 96, 512 };
#define DRY_CAP 2048
static int16_t *s_dry;                           /* the NS input's recent history, for the mix */
static uint32_t s_dry_w;                         /* samples written to it since the capture started */
static int64_t s_ns_us;                          /* this capture's NS time, for its CPU figure */
static uint32_t s_ns_frames;

/* One canceller per mode, made on first use and kept: ESP-SR 2.5.2's aec_destroy() of an SR mode frees its FFT
 * twice (tlsf assert, box.afe band 2026-12-10), so a handle is never destroyed. The capture path and the band
 * test share them (never at once: s_running is the test's, and the test refuses while captures run). */
static aec_handle_t *s_aec_cache[5];
static portMUX_TYPE s_aec_cache_mux = portMUX_INITIALIZER_UNLOCKED;

static aec_handle_t *aec_for(int mode)
{
    if (mode < 0 || mode > 4 || mode == 2) return NULL;
    if (!s_aec_cache[mode]) {
        aec_handle_t *h = aec_create(16000, 4, 1, (aec_mode_t)mode);
        portENTER_CRITICAL(&s_aec_cache_mux);
        if (!s_aec_cache[mode]) s_aec_cache[mode] = h;
        portEXIT_CRITICAL(&s_aec_cache_mux);
    }
    return s_aec_cache[mode];
}

/* The reading task's own. */
static aec_handle_t *s_aec;
static ns_handle_t s_ns;
static bool s_aec_failed;
static int s_want = -1;          /* the mode last asked for */
static int s_mode = -1;          /* what runs: s_want, or less when a part didn't start */
static int64_t s_last_us;
static int16_t *s_in, *s_nsq, *s_out, *s_mic_f, *s_ref_f, *s_aec_f;
static size_t s_in_n, s_nsq_n, s_out_n;
static uint32_t s_frames, s_under;
/* Echo figures over the last 2 s with a reference (muse_afe_log_state). */
static double s_e_mic, s_e_out, s_e_ref;
static uint32_t s_e_frames;
static volatile float s_ref_db = -100, s_erle_db = NAN;

/* The reference queue: the writing task in, the reading task out. */
static portMUX_TYPE s_ref_mux = portMUX_INITIALIZER_UNLOCKED;
static int16_t *s_ref;
static size_t s_ref_head, s_ref_n;   /* oldest at head */
static volatile bool s_ref_on;       /* MUSE_AFE_ON and the queue exists, not idle: the writer feeds it */
static bool s_idle, s_paused;        /* idle reads pass through (muse_afe_idle); paused: a processed read restarts */

const char *muse_afe_mode_name(muse_afe_mode_t mode)
{
    return mode == MUSE_AFE_OFF ? "off" : mode == MUSE_AFE_NS ? "ns" : "on";
}

void muse_afe_set_mode(muse_afe_mode_t mode)
{
    if (mode < MUSE_AFE_OFF || mode > MUSE_AFE_ON) return;
    if (atomic_exchange(&s_mode_req, mode) != (int)mode) ESP_LOGI(TAG, "afe mode %s", muse_afe_mode_name(mode));
}

muse_afe_mode_t muse_afe_mode(void)
{
    return (muse_afe_mode_t)atomic_load(&s_mode_req);
}

void muse_afe_ref(const int16_t *mono, size_t n, bool mute)
{
#if MUSE_AUDIO_WIDE
    (void)mono, (void)n, (void)mute;   /* bus-rate samples here: the echo canceller isn't offered */
#else
    if (!s_ref_on) return;
    portENTER_CRITICAL(&s_ref_mux);
    for (size_t i = 0; i < n; i++) {
        size_t at = (s_ref_head + s_ref_n) % REF_CAP;
        s_ref[at] = mute ? 0 : mono[i];
        if (s_ref_n < REF_CAP) s_ref_n++;
        else s_ref_head = (s_ref_head + 1) % REF_CAP;   /* full: the oldest goes */
    }
    portEXIT_CRITICAL(&s_ref_mux);
#endif
}

/* The next AEC_N reference samples (zeros where the speaker queued none: it plays silence then). */
static void ref_take(int16_t *out)
{
    portENTER_CRITICAL(&s_ref_mux);
    size_t k = s_ref_n < AEC_N ? s_ref_n : AEC_N;
    for (size_t i = 0; i < k; i++) out[i] = s_ref[(s_ref_head + i) % REF_CAP];
    s_ref_head = (s_ref_head + k) % REF_CAP;
    s_ref_n -= k;
    portEXIT_CRITICAL(&s_ref_mux);
    if (k < AEC_N) memset(out + k, 0, (AEC_N - k) * sizeof(int16_t));
}

static void ref_trim(size_t keep)
{
    portENTER_CRITICAL(&s_ref_mux);
    if (s_ref_n > keep) {
        s_ref_head = (s_ref_head + s_ref_n - keep) % REF_CAP;
        s_ref_n = keep;
    }
    portEXIT_CRITICAL(&s_ref_mux);
}

static bool buffers(void)
{
    if (s_in) return true;
    const uint32_t caps = MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT;
    s_in = heap_caps_aligned_calloc(16, IN_CAP, sizeof(int16_t), caps);
    s_nsq = heap_caps_aligned_calloc(16, NSQ_CAP, sizeof(int16_t), caps);
    s_out = heap_caps_aligned_calloc(16, OUT_CAP, sizeof(int16_t), caps);
    s_mic_f = heap_caps_aligned_calloc(16, AEC_MAX, sizeof(int16_t), caps);
    s_ref_f = heap_caps_aligned_calloc(16, AEC_MAX, sizeof(int16_t), caps);
    s_aec_f = heap_caps_aligned_calloc(16, AEC_MAX, sizeof(int16_t), caps);
    s_ref = heap_caps_calloc(REF_CAP, sizeof(int16_t), caps);
    s_dry = heap_caps_calloc(DRY_CAP, sizeof(int16_t), caps);
    if (s_in && s_nsq && s_out && s_mic_f && s_ref_f && s_aec_f && s_ref && s_dry) return true;
    ESP_LOGE(TAG, "afe: no PSRAM for its buffers; captures stay unprocessed");
    heap_caps_free(s_in), heap_caps_free(s_nsq), heap_caps_free(s_out);
    heap_caps_free(s_mic_f), heap_caps_free(s_ref_f), heap_caps_free(s_aec_f), heap_caps_free(s_ref);
    heap_caps_free(s_dry);
    s_in = s_nsq = s_out = s_mic_f = s_ref_f = s_aec_f = s_ref = s_dry = NULL;
    return false;
}

/* Sets up for mode (handles made once and kept: the AEC's 26 KB of internal RAM is best taken early and held). */
static int setup(int mode)
{
    if (mode == MUSE_AFE_OFF || !buffers()) {
        s_ref_on = false;
        return MUSE_AFE_OFF;
    }
    if (!s_ns) {
        s_ns = ns_pro_create(NS_MS, 1, RATE);
        if (!s_ns) {
            ESP_LOGE(TAG, "afe: noise suppression didn't start (int free %u)", (unsigned)int_free());
            s_ref_on = false;
            return MUSE_AFE_OFF;
        }
    }
#if MUSE_AUDIO_WIDE
    if (mode == MUSE_AFE_ON) mode = MUSE_AFE_NS;
#else
    if (mode == MUSE_AFE_ON && !s_aec && !s_aec_failed) {
        s_aec = aec_for(s_aec_mode);
        int n = s_aec ? aec_get_chunksize(s_aec) : 0;
        if (!s_aec || n < 1 || n > AEC_MAX) {
            ESP_LOGE(TAG, "afe: echo cancellation didn't start (int free %u, chunk %d); noise suppression alone",
                     (unsigned)int_free(), s_aec ? n : 0);
            s_aec = NULL;
            s_aec_failed = true;
        }
    }
    if (mode == MUSE_AFE_ON && !s_aec) mode = MUSE_AFE_NS;
#endif
    /* The frame sizes follow the canceller and the NS engine (before restart(): LATENCY depends on them). */
    s_aec_n = mode == MUSE_AFE_ON ? aec_get_chunksize(s_aec) : 256;
    s_ns_eng = atomic_load(&s_ns_eng_req) == NS_NSNET && s_nsn ? NS_NSNET : NS_WEBRTC;
    s_ns_n = s_ns_eng == NS_NSNET ? s_nsn_if->get_samp_chunksize(s_nsn) : NS_N;
    s_ref_on = mode == MUSE_AFE_ON && !s_paused;
    return mode;
}

/* A capture starts (or the mode changed): empty queues, the output's fixed delay filled with silence. */
static void restart(void)
{
    s_in_n = 0;
    s_nsq_n = 0;
    s_out_n = LATENCY;
    memset(s_out, 0, LATENCY * sizeof(int16_t));
    ref_trim(REF_KEEP);
    s_hold = 0;
    s_aec_used = false;
    memset(s_dry, 0, DRY_CAP * sizeof(int16_t));
    s_dry_w = 0;
    s_ns_us = 0;
    s_ns_frames = 0;
}

/* One NS frame: in (s_ns_n samples) suppressed into out, then mixed with the input lined up by the engine's lag. */
static void ns_frame(int16_t *in, int16_t *out)
{
    int n = s_ns_n;
    int64_t t = esp_timer_get_time();
    if (s_ns_eng == NS_NSNET && !atomic_load(&s_running)) s_nsn_if->process(s_nsn, in, out);
    else if (s_ns_eng == NS_NSNET) memcpy(out, in, n * sizeof(int16_t));   /* (the lag test holds NSNet2) */
    else ns_process(s_ns, in, out);
    s_ns_us += esp_timer_get_time() - t;
    s_ns_frames++;
    uint32_t base = s_dry_w;
    for (int i = 0; i < n; i++) s_dry[(base + i) % DRY_CAP] = in[i];
    s_dry_w += n;
    int mix = atomic_load(&s_ns_mix);
    if (mix >= 100) return;
    int lag = s_ns_lag[s_ns_eng];
    float w = mix / 100.0f;
    for (int i = 0; i < n; i++) {
        int64_t at = (int64_t)base + i - lag;
        float dry = at >= 0 ? s_dry[at % DRY_CAP] : 0;
        float y = w * out[i] + (1.0f - w) * dry;
        out[i] = (int16_t)(y > 32767 ? 32767 : y < -32768 ? -32768 : y);
    }
}

static void echo_stats(const int16_t *mic, const int16_t *ref, const int16_t *out)
{
    double em = 0, eo = 0, er = 0;
    for (int i = 0; i < AEC_N; i++) {
        em += (double)mic[i] * mic[i];
        eo += (double)out[i] * out[i];
        er += (double)ref[i] * ref[i];
    }
    float ref_db = 10.0f * log10f((float)(er / AEC_N) / (32768.0f * 32768.0f) + 1e-12f);
    s_ref_db = ref_db;
    if (ref_db < -50.0f) return;   /* the speaker is (nearly) silent: nothing to cancel */
    s_e_mic += em;
    s_e_out += eo;
    s_e_ref += er;
    if (++s_e_frames >= 2 * RATE / AEC_N) {
        s_erle_db = 10.0f * log10f((float)((s_e_mic + 1.0) / (s_e_out + 1.0)));
        s_e_mic = s_e_out = s_e_ref = 0;
        s_e_frames = 0;
    }
}

void muse_afe_idle(bool idle)
{
    s_idle = idle;
}

/* A serial replay (muse_afe_replay_line) owns the state: the reading task's reads pass through meanwhile. s_in_proc
 * is up while the reading task is inside, so a replay waits it out before taking over. */
static atomic_bool s_replay, s_in_proc;
static bool s_replaying;   /* the replay's own calls into process_core: no gap restarts (it runs faster than live) */
static void process_core(int16_t *mono, size_t n);

void muse_afe_process(int16_t *mono, size_t n)
{
    if (atomic_load(&s_replay)) return;
    atomic_store(&s_in_proc, true);
    if (atomic_load(&s_replay)) {
        atomic_store(&s_in_proc, false);
        return;
    }
    if (s_idle) {
        if (!s_paused) {
            s_paused = true;
            s_ref_on = false;
            static uint32_t logged;
            if (s_frames != logged) {   /* a capture just ended: its figures, once */
                logged = s_frames;
                muse_afe_log_state();
            }
        }
        atomic_store(&s_in_proc, false);
        return;
    }
    if (s_paused) {
        s_paused = false;
        s_ref_on = s_mode == MUSE_AFE_ON;
        s_last_us = 0;   /* (below) a gap: start afresh */
    }
    process_core(mono, n);
    atomic_store(&s_in_proc, false);
}

static void process_core(int16_t *mono, size_t n)
{
    int am = atomic_load(&s_aec_mode_req);
    if (am != s_aec_mode) {
        s_aec_mode = am;
        s_aec = NULL;   /* (kept in the cache) */
        s_aec_failed = false;
        s_want = -1;   /* set up again, with the new canceller */
    }
    int ne = atomic_load(&s_ns_eng_req) == NS_NSNET && s_nsn ? NS_NSNET : NS_WEBRTC;
    if (ne != s_ns_eng && s_mode != MUSE_AFE_OFF) s_want = -1;   /* the engine changed (or NSNet2 just loaded) */
    int want = atomic_load(&s_mode_req);
    int64_t now = esp_timer_get_time();
    if (want != s_want) {
        s_want = want;
        s_mode = setup(want);
        if (s_mode != MUSE_AFE_OFF) restart();
    } else if (s_mode != MUSE_AFE_OFF && !s_replaying && now - s_last_us > GAP_US) {
        restart();
    }
    s_last_us = now;
    if (s_mode == MUSE_AFE_OFF) return;
    while (n) {
        size_t take = n < IN_CAP - s_in_n ? n : IN_CAP - s_in_n;
        memcpy(s_in + s_in_n, mono, take * sizeof(int16_t));
        s_in_n += take;
        while (s_in_n >= AEC_N) {
            memcpy(s_mic_f, s_in, AEC_N * sizeof(int16_t));
            memmove(s_in, s_in + AEC_N, (s_in_n - AEC_N) * sizeof(int16_t));
            s_in_n -= AEC_N;
            const int16_t *f = s_mic_f;
            if (s_mode == MUSE_AFE_ON && !atomic_load(&s_running)) {   /* (a test may hold the canceller) */
                ref_take(s_ref_f);
                double er = 0;
                for (int i = 0; i < AEC_N; i++) er += (double)s_ref_f[i] * s_ref_f[i];
                bool playing = 10.0f * log10f((float)(er / AEC_N) / (32768.0f * 32768.0f) + 1e-12f) > REF_ON_DB;
                if (playing) s_hold = HOLD_FRAMES;
                bool run = s_hold > 0;
                if (s_hold > 0 && !playing) s_hold--;
                if (run || s_aec_used) {
                    aec_process(s_aec, s_mic_f, s_ref_f, s_aec_f);
                    echo_stats(s_mic_f, s_ref_f, s_aec_f);
                    s_aec_frames++;
                    if (run != s_aec_used) {   /* switching: fade across this frame, no click */
                        for (int i = 0; i < AEC_N; i++) {
                            float w = (float)(i + 1) / AEC_N;
                            if (!run) w = 1.0f - w;
                            s_aec_f[i] = (int16_t)(w * s_aec_f[i] + (1.0f - w) * s_mic_f[i]);
                        }
                    }
                    s_aec_used = run;
                    f = s_aec_f;
                }
            }
            memcpy(s_nsq + s_nsq_n, f, AEC_N * sizeof(int16_t));
            s_nsq_n += AEC_N;
            while (s_nsq_n >= (size_t)s_ns_n) {
                ns_frame(s_nsq, s_out + s_out_n);   /* OUT_CAP leaves room: s_out_n < LATENCY + AEC_N */
                s_out_n += s_ns_n;
                memmove(s_nsq, s_nsq + s_ns_n, (s_nsq_n - s_ns_n) * sizeof(int16_t));
                s_nsq_n -= s_ns_n;
            }
            s_frames++;
        }
        size_t give = take < s_out_n ? take : s_out_n;
        memcpy(mono, s_out, give * sizeof(int16_t));
        memmove(s_out, s_out + give, (s_out_n - give) * sizeof(int16_t));
        s_out_n -= give;
        if (give < take) {   /* shouldn't happen (LATENCY covers the frames' slack): silence, counted */
            memset(mono + give, 0, (take - give) * sizeof(int16_t));
            s_under++;
        }
        mono += take;
        n -= take;
    }
}

void muse_afe_log_state(void)
{
    char erle[12];
    float e = s_erle_db;
    if (isnan(e)) snprintf(erle, sizeof(erle), "-");
    else snprintf(erle, sizeof(erle), "%.1f", e);
    /* ns_cpu: this capture's NS time over its audio time, % of one core. */
    unsigned cpu10 = s_ns_frames ? (unsigned)(s_ns_us * 16 / ((int64_t)s_ns_frames * s_ns_n)) : 0;
    ESP_LOGI(TAG, "afe mode=%s run=%s%s aec=%s ns=%s mix=%d ns_cpu=%u.%u%% lat_ms=%d frames=%u aec_frames=%u "
             "under=%u ref_db=%.0f erle_db=%s",
             muse_afe_mode_name(muse_afe_mode()), s_mode < 0 ? "-" : muse_afe_mode_name(s_mode),
             s_paused ? " (idle)" : "", s_aec ? muse_afe_aec_mode_name(s_aec_mode) : "-",
             s_ns_names[s_ns_eng], atomic_load(&s_ns_mix), cpu10 / 10, cpu10 % 10,
             (int)((LATENCY + s_ns_lag[s_ns_eng]) * 1000 / RATE),
             (unsigned)s_frames, (unsigned)s_aec_frames, (unsigned)s_under, s_ref_db, erle);
}

void muse_afe_echo_test(void (*fed)(void))
{
    static const muse_afe_mode_t modes[] = { MUSE_AFE_OFF, MUSE_AFE_NS, MUSE_AFE_ON };
    muse_afe_mode_t was = muse_afe_mode();
    int16_t play[MUSE_AUDIO_CHUNK], cap[MUSE_AUDIO_CHUNK];
    uint32_t seed = 12345;
    float lp = 0;
    for (size_t m = 0; m < sizeof(modes) / sizeof(modes[0]); m++) {
        muse_afe_set_mode(modes[m]);
        s_erle_db = NAN;
        double e = 0;
        size_t got = 0;
        const size_t chunks = 3 * RATE / MUSE_AUDIO_CHUNK;
        size_t t = 0;
        for (size_t c = 0; c < chunks; c++) {
            for (int i = 0; i < MUSE_AUDIO_CHUNK; i++, t++) {
                seed = seed * 1664525u + 1013904223u;
                float w = (float)(int32_t)seed / 2147483648.0f;
                lp += 0.35f * (w - lp);   /* tilted toward speech's lows */
                /* 4 bursts a second, 150 ms each, raised-cosine edges. */
                size_t ph = t % (RATE / 4);
                float env = ph < RATE * 15 / 100 ? 0.5f - 0.5f * cosf(2.0f * (float)M_PI * ph / (RATE * 15 / 100)) : 0;
                play[i] = (int16_t)(lp * env * 0.125f * 2.0f * 32767.0f);
            }
            if (muse_audio_write(play, MUSE_AUDIO_CHUNK) != ESP_OK || muse_audio_read(cap, MUSE_AUDIO_CHUNK) != ESP_OK) {
                ESP_LOGW(TAG, "afe echo: audio failed");
                muse_afe_set_mode(was);
                return;
            }
            if (fed) fed();
            if (c >= chunks / 3) {   /* the last 2 s: the echo canceller has adapted */
                for (int i = 0; i < MUSE_AUDIO_CHUNK; i++) e += (double)cap[i] * cap[i];
                got += MUSE_AUDIO_CHUNK;
            }
        }
        float db = 10.0f * log10f((float)(e / (got ? got : 1)) / (32768.0f * 32768.0f) + 1e-12f);
        float erle = s_erle_db;
        if (modes[m] == MUSE_AFE_ON && !isnan(erle)) {
            ESP_LOGI(TAG, "afe echo %s: mic_db=%.1f erle_db=%.1f", muse_afe_mode_name(modes[m]), db, erle);
        } else {
            ESP_LOGI(TAG, "afe echo %s: mic_db=%.1f", muse_afe_mode_name(modes[m]), db);
        }
    }
    static const int16_t zeros[MUSE_AUDIO_CHUNK];
    muse_audio_write(zeros, MUSE_AUDIO_CHUNK);
    muse_afe_set_mode(was);
    muse_afe_log_state();
}

static const char *const s_aec_names[] = { "sr_low", "sr_high", "?", "voip_low", "voip_high" };

const char *muse_afe_aec_mode_name(int mode)
{
    return mode >= 0 && mode <= 4 ? s_aec_names[mode] : "?";
}

bool muse_afe_set_aec_mode(const char *name)
{
    for (int m = 0; m <= 4; m++) {
        /* Not voip_high: 52 KB of internal RAM beside the other modes' kept handles (68 KB free with three). */
        if (m != 2 && m != AEC_MODE_VOIP_HIGH_PERF && !strcmp(name, s_aec_names[m])) {
            atomic_store(&s_aec_mode_req, m);
            ESP_LOGI(TAG, "afe aec mode %s (from the next capture)", name);
            return true;
        }
    }
    return false;
}

/* ---- box.afe band: each AEC mode's passband, offline ---- */

typedef struct { float b0, b1, b2, a1, a2, z1, z2; } biquad_t;

static float bq(biquad_t *f, float x)
{
    float y = f->b0 * x + f->z1;
    f->z1 = f->b1 * x - f->a1 * y + f->z2;
    f->z2 = f->b2 * x - f->a2 * y;
    return y;
}

/* 2nd-order Butterworth at fs/4 (4 kHz), twice: 24 dB/octave. */
static void bands(const int16_t *x, int n, biquad_t *lp, biquad_t *hp, double *lo, double *hi)
{
    for (int i = 0; i < n; i++) {
        float l = bq(&lp[1], bq(&lp[0], x[i])), h = bq(&hp[1], bq(&hp[0], x[i]));
        *lo += (double)l * l;
        *hi += (double)h * h;
    }
}

static void band_task(void *unused)
{
    /* Not VOIP_HIGH_PERF: 52 KB more internal RAM, kept (aec_for), beside these three (68 KB free after). */
    static const int modes[] = { AEC_MODE_SR_LOW_COST, AEC_MODE_SR_HIGH_PERF, AEC_MODE_VOIP_LOW_COST };
    const uint32_t caps = MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT;
    int16_t *mic = heap_caps_aligned_calloc(16, AEC_MAX, sizeof(int16_t), caps);
    int16_t *ref = heap_caps_aligned_calloc(16, AEC_MAX, sizeof(int16_t), caps);
    int16_t *out = heap_caps_aligned_calloc(16, AEC_MAX, sizeof(int16_t), caps);
    for (size_t m = 0; mic && ref && out && m < sizeof(modes) / sizeof(modes[0]); m++) {
        /* ref: 0 silent speaker; 1 the speaker playing noise unrelated to the mic (no echo in it). */
        for (int with_ref = 0; with_ref < 2; with_ref++) {
            aec_handle_t *aec = aec_for(modes[m]);
            if (!aec) {
                ESP_LOGW(TAG, "afe band %s: didn't start", muse_afe_aec_mode_name(modes[m]));
                break;
            }
            const int bn = aec_get_chunksize(aec);   /* its own frame: 256 or 512 */
            if (bn < 1 || bn > AEC_MAX) break;
            const biquad_t lp0 = { 0.29289f, 0.58579f, 0.29289f, 0, 0.17157f, 0, 0 };
            const biquad_t hp0 = { 0.29289f, -0.58579f, 0.29289f, 0, 0.17157f, 0, 0 };
            biquad_t lpi[2] = { lp0, lp0 }, hpi[2] = { hp0, hp0 }, lpo[2] = { lp0, lp0 }, hpo[2] = { hp0, hp0 };
            double ilo = 0, ihi = 0, olo = 0, ohi = 0;
            uint32_t seed = 777;
            const int frames = 2 * RATE / bn;
            for (int f = 0; f < frames; f++) {
                for (int i = 0; i < bn; i++) {
                    seed = seed * 1664525u + 1013904223u;
                    mic[i] = (int16_t)((int32_t)seed >> 20);   /* white, about -18 dBFS */
                    seed = seed * 1664525u + 1013904223u;
                    ref[i] = with_ref ? (int16_t)((int32_t)seed >> 19) : 0;
                }
                aec_process(aec, mic, ref, out);
                if (f >= frames / 4) {   /* after it settles */
                    bands(mic, bn, lpi, hpi, &ilo, &ihi);
                    bands(out, bn, lpo, hpo, &olo, &ohi);
                } else {
                    double d0 = 0, d1 = 0;   /* (run the filters in) */
                    bands(mic, bn, lpi, hpi, &d0, &d1);
                    bands(out, bn, lpo, hpo, &d0, &d1);
                }
                if (f % 16 == 15) vTaskDelay(1);
            }
            ESP_LOGI(TAG, "afe band %s ref=%d: below4k %.1f dB, above4k %.1f dB", muse_afe_aec_mode_name(modes[m]),
                     with_ref, 10.0 * log10((olo + 1) / (ilo + 1)), 10.0 * log10((ohi + 1) / (ihi + 1)));
        }
    }
    heap_caps_free(mic), heap_caps_free(ref), heap_caps_free(out);
    atomic_store(&s_running, false);
    vTaskDeleteWithCaps(NULL);
}

bool muse_afe_band_test(void)
{
    if (!s_paused && s_mode == MUSE_AFE_ON && esp_timer_get_time() - s_last_us < 1000000) {
        ESP_LOGW(TAG, "afe band: a capture is running; try again after it");
        return false;
    }
    if (atomic_exchange(&s_running, true)) {
        ESP_LOGW(TAG, "afe test already running");
        return false;
    }
    if (xTaskCreatePinnedToCoreWithCaps(band_task, "afe_band", PROBE_STACK, NULL, 3, NULL, 1,
                                        MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) != pdPASS) {
        atomic_store(&s_running, false);
        return false;
    }
    return true;
}


/* ---- The noise suppression engine: webrtc or nsnet (NSNet2) ---- */

/* Makes NSNet2 from the "model" partition, once; the capture path picks it up at its next frame. */
static bool nsnet_make(void)
{
    if (s_nsn) return true;
    if (s_nsn_failed) return false;
    size_t int0 = int_free(), ps0 = ram_free();
    int64_t t0 = esp_timer_get_time();
    srmodel_list_t *models = esp_srmodel_init("model");
    char *name = models ? esp_srmodel_filter(models, ESP_NSNET_PREFIX, NULL) : NULL;
    const esp_nsn_iface_t *nif = name ? esp_nsnet_handle_from_name(name) : NULL;
    esp_nsn_data_t *d = nif ? nif->create(name) : NULL;
    int chunk = d ? nif->get_samp_chunksize(d) : 0, rate = d ? nif->get_samp_rate(d) : 0;
    if (!d || chunk < 1 || chunk > NS_MAX || rate != RATE) {
        ESP_LOGE(TAG, "afe nsnet: not available (model %s, chunk %d, rate %d): webrtc stays",
                 name ? name : "none in the model partition", chunk, rate);
        s_nsn_failed = true;
        return false;
    }
    s_nsn_if = nif;
    s_nsn = d;
    ESP_LOGI(TAG, "afe nsnet: %s ready in %d ms, chunk %d (%d ms), int_used=%dK psram_used=%dK", name,
             (int)((esp_timer_get_time() - t0) / 1000), chunk, chunk * 1000 / RATE,
             (int)(int0 - int_free()) / 1024, (int)(ps0 - ram_free()) / 1024);
    return true;
}

static void nsnet_load_task(void *unused)
{
    nsnet_make();
    atomic_store(&s_nsn_loading, false);
    vTaskDelete(NULL);
}

bool muse_afe_set_ns_engine(const char *name)
{
    int e = !strcmp(name, "webrtc") ? NS_WEBRTC : !strcmp(name, "nsnet") ? NS_NSNET : -1;
    if (e < 0) return false;
    if (e == NS_NSNET && s_nsn_failed) {
        ESP_LOGW(TAG, "afe nsnet: no model on this box; webrtc stays");
        return false;
    }
    if (e == NS_NSNET && !s_nsn && !atomic_exchange(&s_nsn_loading, true)) {
        /* Internal-RAM stack: loading reads the model partition, and flash reads can't run on a PSRAM stack. */
        if (xTaskCreatePinnedToCore(nsnet_load_task, "afe_nsn", 6144, NULL, 3, NULL, 1) != pdPASS) {
            atomic_store(&s_nsn_loading, false);
            return false;
        }
    }
    atomic_store(&s_ns_eng_req, e);
    ESP_LOGI(TAG, "afe ns engine %s (from the next frame%s)", name, e == NS_NSNET && !s_nsn ? ", once loaded" : "");
    return true;
}

const char *muse_afe_ns_engine_name(void)
{
    return s_ns_names[atomic_load(&s_ns_eng_req)];
}

void muse_afe_set_ns_mix(int percent)
{
    percent = percent < 0 ? 0 : percent > 100 ? 100 : percent;
    atomic_store(&s_ns_mix, percent);
    ESP_LOGI(TAG, "afe ns mix %d%%", percent);
}

int muse_afe_ns_mix(void)
{
    return atomic_load(&s_ns_mix);
}

/* ---- box.afe nslag: the engine's delay and cost, offline ---- */

#define LAG_SECONDS 2
#define LAG_MAX 1024

static void lag_task(void *unused)
{
    int eng = atomic_load(&s_ns_eng_req) == NS_NSNET && s_nsn ? NS_NSNET : NS_WEBRTC;
    int n = eng == NS_NSNET ? s_nsn_if->get_samp_chunksize(s_nsn) : NS_N;
    const int total = LAG_SECONDS * RATE / n * n;
    const uint32_t caps = MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT;
    int16_t *x = heap_caps_calloc(total, sizeof(int16_t), caps);
    int16_t *y = heap_caps_calloc(total, sizeof(int16_t), caps);
    ns_handle_t wns = eng == NS_WEBRTC ? ns_pro_create(NS_MS, 1, RATE) : NULL;
    if (x && y && (eng == NS_NSNET || wns)) {
        /* A voiced sound whose pitch glides 110-230 Hz (no repeating period to fool the correlation), harmonics to
         * 4 kHz falling 6 dB/octave, a 4 Hz syllable envelope, and a little noise under it: speech enough to keep. */
        double ph = 0;
        uint32_t seed = 4242;
        for (int i = 0; i < total; i++) {
            double t = (double)i / RATE;
            double f0 = 170 + 60 * sin(2 * M_PI * 0.7 * t);
            ph += 2 * M_PI * f0 / RATE;
            double v = 0;
            for (int k = 1; k * f0 < 4000; k++) v += sin(k * ph) / k;
            double env = 0.5 - 0.5 * cos(2 * M_PI * 4 * t);
            seed = seed * 1664525u + 1013904223u;
            x[i] = (int16_t)(3000 * env * v + ((int32_t)seed >> 24));
        }
        size_t int0 = int_free(), ps0 = ram_free();
        int64_t us = 0;
        for (int i = 0; i < total; i += n) {
            int64_t t = esp_timer_get_time();
            if (eng == NS_NSNET) s_nsn_if->process(s_nsn, x + i, y + i);
            else ns_process(wns, x + i, y + i);
            us += esp_timer_get_time() - t;
            if ((i / n) % 8 == 7) vTaskDelay(1);
        }
        /* The lag with the best normalized correlation, over the second half (settled). */
        int best = 0;
        double best_c = -2;
        const int from = total / 2, len = total - from - LAG_MAX;
        for (int lag = 0; lag < LAG_MAX && len > 0; lag++) {
            double xy = 0, xx = 0, yy = 0;
            for (int i = from; i < from + len; i++) {
                double a = x[i - 0], b = y[i + lag];
                xy += a * b, xx += a * a, yy += b * b;
            }
            double c = xy / (sqrt(xx * yy) + 1e-9);
            if (c > best_c) best_c = c, best = lag;
            if (lag % 64 == 63) vTaskDelay(1);
        }
        s_ns_lag[eng] = best;
        unsigned frames = total / n;
        unsigned cpu10 = (unsigned)(us * 16 / ((int64_t)frames * n));
        ESP_LOGI(TAG, "afe nslag %s: lag=%d (%d.%d ms) corr=%.2f us_per_frame=%u frame_ms=%d cpu_pct=%u.%u "
                 "psram_used=%dK int_used=%dK", s_ns_names[eng], best, best * 10 / 16 / 10, best * 10 / 16 % 10,
                 best_c, (unsigned)(us / frames), n * 1000 / RATE, cpu10 / 10, cpu10 % 10,
                 (int)(ps0 - ram_free()) / 1024, (int)(int0 - int_free()) / 1024);
    } else {
        ESP_LOGW(TAG, "afe nslag: no memory");
    }
    if (wns) ns_destroy(wns);
    heap_caps_free(x), heap_caps_free(y);
    atomic_store(&s_running, false);
    vTaskDeleteWithCaps(NULL);
}

bool muse_afe_ns_lag_test(void)
{
    if (!s_paused && s_mode != MUSE_AFE_OFF && esp_timer_get_time() - s_last_us < 1000000) {
        ESP_LOGW(TAG, "afe nslag: a capture is running; try again after it");
        return false;
    }
    if (atomic_exchange(&s_running, true)) {
        ESP_LOGW(TAG, "afe test already running");
        return false;
    }
    if (xTaskCreatePinnedToCoreWithCaps(lag_task, "afe_lag", PROBE_STACK, NULL, 3, NULL, 1,
                                        MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) != pdPASS) {
        atomic_store(&s_running, false);
        return false;
    }
    return true;
}


/* ---- Serial replay: recorded audio through the capture path's own processing (muse_afe.h) ---- */

#define RP_MAX 320   /* samples per data line (20 ms, a live read's): 856 base64 characters, inside the 1024-byte line */

static int16_t *s_rp_buf;
static size_t s_rp_n;
static int s_rp_cmd;                  /* 1 begin, 2 data, 3 end */
static int s_rp_eng, s_rp_mix;        /* begin's */
static int s_rp_save_mode, s_rp_save_eng, s_rp_save_mix;
static int s_rp_lag;                  /* begin's answer: output delay in samples */
static uint32_t s_rp_under0;
static SemaphoreHandle_t s_rp_go, s_rp_done;
static bool s_rp_open;

/* Answers straight to the USB port (muse_console_write), whole: printf also goes out the 115200-baud console UART
 * (the secondary console setup), which took ~75 ms per data line and could split one. */
static void rp_say(const char *fmt, ...)
{
    static char line[RP_MAX * 2 * 4 / 3 + 32];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(line, sizeof(line) - 1, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if (n > (int)sizeof(line) - 2) n = sizeof(line) - 2;
    line[n++] = '\n';
    /* In pieces: the driver's TX ring is 256 bytes, and a write bigger than it is refused whole. */
    for (int i = 0; i < n; i += 128) muse_console_write(line + i, n - i < 128 ? n - i : 128);
}

static const char B64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static int b64_val(char c)
{
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    return c == '+' ? 62 : c == '/' ? 63 : -1;
}

/* Decodes into out (cap bytes); the byte count, or -1. */
static int b64_decode(const char *s, uint8_t *out, int cap)
{
    int n = 0, bits = 0;
    uint32_t acc = 0;
    for (; *s && *s != '='; s++) {
        int v = b64_val(*s);
        if (v < 0) return -1;
        acc = (acc << 6) | (uint32_t)v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            if (n >= cap) return -1;
            out[n++] = (uint8_t)(acc >> bits);
        }
    }
    return n;
}

static void b64_encode(const uint8_t *in, int n, char *out)
{
    int o = 0;
    for (int i = 0; i < n; i += 3) {
        uint32_t v = (uint32_t)in[i] << 16 | (i + 1 < n ? (uint32_t)in[i + 1] << 8 : 0) | (i + 2 < n ? in[i + 2] : 0);
        out[o++] = B64[v >> 18 & 63];
        out[o++] = B64[v >> 12 & 63];
        out[o++] = i + 1 < n ? B64[v >> 6 & 63] : '=';
        out[o++] = i + 2 < n ? B64[v & 63] : '=';
    }
    out[o] = 0;
}

/* The replay's worker: NSNet2 wants a big stack (PSRAM, as the tests'), not the console task's. */
static void rp_task(void *unused)
{
    for (;;) {
        xSemaphoreTake(s_rp_go, portMAX_DELAY);
        int cmd = s_rp_cmd;
        if (cmd == 1) {
            s_rp_save_mode = atomic_load(&s_mode_req);
            s_rp_save_eng = atomic_load(&s_ns_eng_req);
            s_rp_save_mix = atomic_load(&s_ns_mix);
            atomic_store(&s_mode_req, s_rp_eng < 0 ? MUSE_AFE_OFF : MUSE_AFE_NS);
            if (s_rp_eng >= 0) atomic_store(&s_ns_eng_req, s_rp_eng);
            atomic_store(&s_ns_mix, s_rp_mix);
            s_replaying = true;
            s_want = atomic_load(&s_mode_req);
            s_mode = setup(s_want);
            if (s_mode != MUSE_AFE_OFF) restart();
            s_last_us = esp_timer_get_time();
            s_rp_under0 = s_under;
            s_rp_lag = s_mode == MUSE_AFE_OFF ? 0 : LATENCY + s_ns_lag[s_ns_eng];
        } else if (cmd == 2) {
            process_core(s_rp_buf, s_rp_n);
        } else {
            atomic_store(&s_mode_req, s_rp_save_mode);
            atomic_store(&s_ns_eng_req, s_rp_save_eng);
            atomic_store(&s_ns_mix, s_rp_save_mix);
            s_replaying = false;
            s_want = -1;          /* the next live capture sets up afresh */
            s_last_us = 0;
            atomic_store(&s_replay, false);
        }
        xSemaphoreGive(s_rp_done);
    }
}

static bool rp_run(int cmd)
{
    s_rp_cmd = cmd;
    xSemaphoreGive(s_rp_go);
    return xSemaphoreTake(s_rp_done, pdMS_TO_TICKS(5000)) == pdTRUE;
}

void muse_afe_replay_line(const char *arg)
{
    if (!strncmp(arg, "d ", 2)) {
        static char out[RP_MAX * 2 * 4 / 3 + 8];
        int nb = s_rp_open ? b64_decode(arg + 2, (uint8_t *)s_rp_buf, RP_MAX * 2) : -1;
        if (nb < 0 || nb % 2) {
            rp_say("@afe.rp err bad data");
            return;
        }
        s_rp_n = nb / 2;
        if (!rp_run(2)) {
            rp_say("@afe.rp err timeout");
            return;
        }
        b64_encode((const uint8_t *)s_rp_buf, nb, out);
        rp_say("@afe.rp o %s", out);
        return;
    }
    if (!strncmp(arg, "begin ", 6)) {
        char eng[12] = "";
        int mix = 100;
        sscanf(arg + 6, "%11s %d", eng, &mix);
        int e = !strcmp(eng, "off") ? -1 : !strcmp(eng, "webrtc") ? NS_WEBRTC : !strcmp(eng, "nsnet") ? NS_NSNET : -2;
        const char *why = NULL;
        if (e == -2) why = "engine: off | webrtc | nsnet";
        else if (atomic_load(&s_running)) why = "a test is running";
        else if (!s_paused && s_mode != MUSE_AFE_OFF && esp_timer_get_time() - s_last_us < 1000000)
            why = "a capture is running";
        if (!why && e == NS_NSNET && !s_nsn) {
            int was = atomic_load(&s_ns_eng_req);
            if (!muse_afe_set_ns_engine("nsnet")) why = "no nsnet model";
            atomic_store(&s_ns_eng_req, was);
            for (int i = 0; !why && !s_nsn && i < 100; i++) {
                if (s_nsn_failed) why = "no nsnet model";
                vTaskDelay(pdMS_TO_TICKS(100));
            }
            if (!why && !s_nsn) why = "nsnet still loading";
        }
        if (!why && !s_rp_buf) {
            s_rp_buf = heap_caps_calloc(RP_MAX, sizeof(int16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
            s_rp_go = xSemaphoreCreateBinary();
            s_rp_done = xSemaphoreCreateBinary();
            if (!s_rp_buf || !s_rp_go || !s_rp_done ||
                xTaskCreatePinnedToCoreWithCaps(rp_task, "afe_rp", PROBE_STACK, NULL, 5, NULL, 1,
                                                MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) != pdPASS) {
                heap_caps_free(s_rp_buf);
                s_rp_buf = NULL;
                why = "no memory";
            }
        }
        if (why) {
            rp_say("@afe.rp err %s", why);
            return;
        }
        if (s_rp_open) rp_run(3);
        atomic_store(&s_replay, true);
        while (atomic_load(&s_in_proc)) vTaskDelay(1);
        s_rp_eng = e;
        s_rp_mix = mix < 0 ? 0 : mix > 100 ? 100 : mix;
        if (!rp_run(1)) {
            atomic_store(&s_replay, false);
            rp_say("@afe.rp err timeout");
            return;
        }
        s_rp_open = true;
        rp_say("@afe.rp ready eng=%s mix=%d lag=%d chunk=%d", e < 0 ? "off" : s_ns_names[s_ns_eng], s_rp_mix,
               s_rp_lag, s_ns_n);
        return;
    }
    if (!strcmp(arg, "end")) {
        uint32_t under = s_under - s_rp_under0;
        if (s_rp_open) rp_run(3);
        s_rp_open = false;
        rp_say("@afe.rp done under=%u", (unsigned)under);
        return;
    }
    rp_say("@afe.rp err usage: begin <off|webrtc|nsnet> [mix] | d <base64 pcm> | end");
}
