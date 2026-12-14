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

#include "muse_micscan.h"

#include <math.h>
#include <stdatomic.h>
#include <string.h>

#include "esp_heap_caps.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/idf_additions.h"
#include "freertos/task.h"
#include "muse_audio.h"

/* "mg." tags are mirrored to the Nordic UART. */
static const char *TAG = "mg.micscan";

#define RATE MUSE_AUDIO_BUS_RATE
#define MAX_SECONDS 8
#define FFT_N 512
#define MAX_LAG 24              /* samples either way: 1.5 ms at 16 kHz, 51 cm of path */

static int16_t *s_buf;          /* interleaved stereo, the two slots before the mix */
static size_t s_cap, s_got;     /* frames */
static atomic_int s_state;      /* 0 idle, 1 armed (filling), 2 analysing */

static const int BANDS[][2] = {
    { 100, 300 }, { 300, 1000 }, { 1000, 2000 }, { 2000, 3000 },
    { 3000, 4000 }, { 4000, 5500 }, { 5500, 7000 }, { 7000, 8000 },
};
#define NBANDS (sizeof(BANDS) / sizeof(BANDS[0]))

void muse_micscan_feed(const int16_t *stereo, size_t frames)
{
    if (atomic_load(&s_state) != 1) return;
    size_t take = frames < s_cap - s_got ? frames : s_cap - s_got;
    memcpy(s_buf + 2 * s_got, stereo, take * 2 * sizeof(int16_t));
    s_got += take;
    if (s_got >= s_cap) atomic_store(&s_state, 2);
}

/* In-place radix-2 complex FFT, n a power of two. */
static void fft(float *re, float *im, int n)
{
    for (int i = 1, j = 0; i < n; i++) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            float t = re[i]; re[i] = re[j]; re[j] = t;
            t = im[i]; im[i] = im[j]; im[j] = t;
        }
    }
    for (int len = 2; len <= n; len <<= 1) {
        float a = -2.0f * (float)M_PI / len;
        for (int i = 0; i < n; i += len) {
            for (int k = 0; k < len / 2; k++) {
                float wr = cosf(a * k), wi = sinf(a * k);
                float ur = re[i + k], ui = im[i + k];
                float vr = re[i + k + len / 2] * wr - im[i + k + len / 2] * wi;
                float vi = re[i + k + len / 2] * wi + im[i + k + len / 2] * wr;
                re[i + k] = ur + vr, im[i + k] = ui + vi;
                re[i + k + len / 2] = ur - vr, im[i + k + len / 2] = ui - vi;
            }
        }
    }
}

static float db(double p) { return 10.0f * log10f((float)p + 1e-12f); }

static void scan_task(void *unused)
{
    const size_t n = s_got;
    const int hop = FFT_N / 2, frames = n > FFT_N ? (int)((n - FFT_N) / hop) : 0;
    const uint32_t caps = MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT;
    float *lr = heap_caps_malloc(FFT_N * sizeof(float), caps), *li = heap_caps_malloc(FFT_N * sizeof(float), caps);
    float *rr = heap_caps_malloc(FFT_N * sizeof(float), caps), *ri = heap_caps_malloc(FFT_N * sizeof(float), caps);
    float *win = heap_caps_malloc(FFT_N * sizeof(float), caps);
    float *fe = heap_caps_malloc((frames + 1) * sizeof(float), caps);
    double *pl = heap_caps_calloc(FFT_N / 2 + 1, sizeof(double), caps), *pr = heap_caps_calloc(FFT_N / 2 + 1, sizeof(double), caps);
    double *pa = heap_caps_calloc(FFT_N / 2 + 1, sizeof(double), caps);
    double *cr = heap_caps_calloc(FFT_N, sizeof(double), caps), *ci = heap_caps_calloc(FFT_N, sizeof(double), caps);
    if (!lr || !li || !rr || !ri || !win || !fe || !pl || !pr || !pa || !cr || !ci || frames < 8) {
        ESP_LOGW(TAG, "micscan: %s", frames < 8 ? "too little audio (hold the talk key and speak)" : "no memory");
        goto done;
    }
    for (int i = 0; i < FFT_N; i++) win[i] = 0.5f - 0.5f * cosf(2.0f * (float)M_PI * i / FFT_N);

    /* Frame energies (both slots), to keep only the louder half: speech, not the pauses. */
    float lvl_l = 0, lvl_r = 0;
    for (int f = 0; f < frames; f++) {
        double e = 0;
        for (int i = 0; i < FFT_N; i++) {
            float a = s_buf[2 * (f * hop + i)], b = s_buf[2 * (f * hop + i) + 1];
            e += (double)a * a + (double)b * b;
        }
        fe[f] = (float)e;
    }
    float sorted_mid = 0;
    {   /* median by counting: fine for a few hundred frames */
        for (int f = 0; f < frames; f++) {
            int below = 0;
            for (int g = 0; g < frames; g++) below += fe[g] < fe[f];
            if (below == frames / 2) { sorted_mid = fe[f]; break; }
        }
    }
    int used = 0;
    for (int f = 0; f < frames; f++) {
        if (fe[f] < sorted_mid) continue;
        used++;
        for (int i = 0; i < FFT_N; i++) {
            float a = s_buf[2 * (f * hop + i)], b = s_buf[2 * (f * hop + i) + 1];
            lvl_l += a * a, lvl_r += b * b;
            lr[i] = a * win[i], li[i] = 0;
            rr[i] = b * win[i], ri[i] = 0;
        }
        fft(lr, li, FFT_N);
        fft(rr, ri, FFT_N);
        for (int k = 0; k <= FFT_N / 2; k++) {
            pl[k] += (double)lr[k] * lr[k] + (double)li[k] * li[k];
            pr[k] += (double)rr[k] * rr[k] + (double)ri[k] * ri[k];
            float sr = 0.5f * (lr[k] + rr[k]), si = 0.5f * (li[k] + ri[k]);
            pa[k] += (double)sr * sr + (double)si * si;
        }
        /* Cross-spectrum L x conj(R), PHAT-weighted (phase only): its inverse peaks at R's delay behind L. */
        for (int k = 0; k < FFT_N; k++) {
            double xr = (double)lr[k] * rr[k] + (double)li[k] * ri[k];
            double xi = (double)li[k] * rr[k] - (double)lr[k] * ri[k];
            double m = sqrt(xr * xr + xi * xi) + 1e-9;
            cr[k] += xr / m, ci[k] += xi / m;
        }
        if (used % 16 == 0) vTaskDelay(1);
    }

    /* GCC-PHAT: inverse FFT of the summed phase-only cross-spectrum (conj trick: forward FFT of the conjugate). */
    for (int k = 0; k < FFT_N; k++) lr[k] = (float)cr[k], li[k] = (float)-ci[k];
    fft(lr, li, FFT_N);
    int best = 0;
    float bv = -1e30f;
    for (int d = -MAX_LAG; d <= MAX_LAG; d++) {
        float v = lr[(d + FFT_N) % FFT_N];
        if (v > bv) bv = v, best = d;
    }
    float y0 = lr[(best - 1 + FFT_N) % FFT_N], y2 = lr[(best + 1 + FFT_N) % FFT_N];
    float frac = (y0 - 2 * bv + y2) != 0 ? 0.5f * (y0 - y2) / (y0 - 2 * bv + y2) : 0;
    /* The inverse of L.conj(R) peaks at -D when R is L delayed by D. lag > 0: slot 1 hears it later than slot 0. */
    float lag = -(best + frac);
    float norm = bv / (float)used / FFT_N;

    ESP_LOGI(TAG, "micscan: %d of %d frames (louder half), slot0 %.1f dBFS, slot1 %.1f dBFS", used, frames,
             db(lvl_l / ((double)used * FFT_N) / (32768.0 * 32768.0)), db(lvl_r / ((double)used * FFT_N) / (32768.0 * 32768.0)));
    ESP_LOGI(TAG, "micscan: delay slot1-slot0 %.2f samples = %d us (%.1f cm of path), phat peak %.2f", lag,
             (int)(lag * 1e6f / RATE), lag * 34300.0f / RATE, norm);
    /* Per band: each slot relative to slot 0's 1-2 kHz, and what the average loses against the louder slot. */
    for (size_t b = 0; b < NBANDS; b++) {
        double sl = 0, sr = 0, sa = 0;
        int lo = BANDS[b][0] * FFT_N / RATE, hi = BANDS[b][1] * FFT_N / RATE;
        if (hi > FFT_N / 2) hi = FFT_N / 2;
        for (int k = lo; k < hi; k++) sl += pl[k], sr += pr[k], sa += pa[k];
        double best1 = sl > sr ? sl : sr;
        ESP_LOGI(TAG, "micscan %4d-%4d Hz: slot0 %6.1f slot1 %6.1f  s1-s0 %+5.1f  avg-vs-louder %+5.1f dB",
                 BANDS[b][0], BANDS[b][1], db(sl), db(sr), db(sr) - db(sl), db(sa) - db(best1));
    }
done:
    heap_caps_free(lr), heap_caps_free(li), heap_caps_free(rr), heap_caps_free(ri), heap_caps_free(win);
    heap_caps_free(fe), heap_caps_free(pl), heap_caps_free(pr), heap_caps_free(pa), heap_caps_free(cr), heap_caps_free(ci);
    atomic_store(&s_state, 0);
    vTaskDeleteWithCaps(NULL);
}

static void wait_task(void *unused)
{
    /* Polls until the reads filled the buffer (or 60 s pass), then analyses here. */
    for (int t = 0; t < 600 && atomic_load(&s_state) == 1; t++) vTaskDelay(pdMS_TO_TICKS(100));
    if (atomic_load(&s_state) == 1) {
        atomic_store(&s_state, 2);   /* stop filling; analyse what came */
        ESP_LOGW(TAG, "micscan: 60 s passed, %u ms of audio came", (unsigned)(s_got * 1000 / RATE));
    }
    scan_task(NULL);
}

bool muse_micscan_start(int seconds)
{
    if (seconds < 1) seconds = 1;
    if (seconds > MAX_SECONDS) seconds = MAX_SECONDS;
    int idle = 0;
    if (!atomic_compare_exchange_strong(&s_state, &idle, 3)) {
        ESP_LOGW(TAG, "micscan: already running");
        return false;
    }
    if (!s_buf) s_buf = heap_caps_malloc((size_t)MAX_SECONDS * RATE * 2 * sizeof(int16_t), MALLOC_CAP_SPIRAM);
    if (!s_buf) {
        atomic_store(&s_state, 0);
        return false;
    }
    s_cap = (size_t)seconds * RATE;
    s_got = 0;
    atomic_store(&s_state, 1);
    if (xTaskCreatePinnedToCoreWithCaps(wait_task, "micscan", 8192, NULL, 2, NULL, 1,
                                        MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) != pdPASS) {
        atomic_store(&s_state, 0);
        return false;
    }
    ESP_LOGI(TAG, "micscan: armed for %d s of mic audio: hold the talk key and speak", seconds);
    return true;
}
