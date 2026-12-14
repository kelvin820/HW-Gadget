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

#include "muse_meter.h"

#include <math.h>
#include <stdlib.h>

#include "esp_log.h"
#include "lvgl.h"
#include "muse_audio.h"
#include "muse_mic_ring.h"

/* "mg." tags are mirrored to the Nordic UART. */
static const char *TAG = "mg.meter";

#define STEP 256                  /* samples per level: 16 ms */
#define HIST 500                  /* the floor: the last 8 s of levels while not capturing */
#define FLOOR_PCT 20              /* ...their 20th percentile (the lowest would sit several dB under the noise) */
#define BINS 240                  /* the levels' histogram: 0.5 dB bins from -120 dBFS up */
#define HOLDOFF_STEPS 31          /* ~0.5 s after a capture ends: its last words stay out of the floor */
#define INTELLIGIBLE_DB (-5.0f)   /* speech this far under the noise at the listener starts to be followed */
#define MASKED_DB (-12.0f)        /* ...and this far under, isn't */
#define ASR_DB 5.0f               /* the recogniser wants the voice this far over the noise at the mic */
#define SPAN_DB 30.0f             /* the level ring's travel: 0 to +30 dB over the floor */

/* Reading task state. */
static float s_hx1, s_hy1, s_lz, s_e;
static int s_step_n;
static uint8_t s_hist[HIST];     /* bins, oldest at s_hist_i once full */
static uint16_t s_bins[BINS];
static int s_hist_n, s_hist_i, s_holdoff;
static uint32_t s_peak_steps;

/* Read by the UI and the console. */
static volatile float s_level = -120.0f, s_floor = -120.0f, s_peak = 0.0f;
static volatile int s_dist_cm = 5;
static volatile bool s_shown = true;

void muse_meter_feed(const int16_t *mono, size_t n)
{
    const float ha = 0.889f;                  /* exp(-2 pi 300 / 16000): one-pole high-pass at 300 Hz */
    const float lb = 0.208f;                  /* exp(-2 pi 4000 / 16000): one-pole low-pass at 4 kHz */
    const float ea = 1.0f / (0.125f * MUSE_AUDIO_RATE);   /* 125 ms */
    for (size_t i = 0; i < n; i++) {
        float x = mono[i];
        float y = ha * (s_hy1 + x - s_hx1);
        s_hx1 = x;
        s_hy1 = y;
        s_lz = (1.0f - lb) * y + lb * s_lz;
        s_e += ea * (s_lz * s_lz - s_e);
        if (++s_step_n < STEP) continue;
        s_step_n = 0;
        float db = 10.0f * log10f(s_e / (32768.0f * 32768.0f) + 1e-12f);
        s_level = db;
        /* The floor learns only while nobody's talking into the box: while capturing (and for a moment after)
         * it holds the room's noise from before the press. */
        if (muse_mic_ring_on()) {
            s_holdoff = HOLDOFF_STEPS;
        } else if (s_holdoff > 0) {
            s_holdoff--;
        } else {
            int bin = (int)((db + 120.0f) * 2.0f);
            bin = bin < 0 ? 0 : bin >= BINS ? BINS - 1 : bin;
            if (s_hist_n == HIST) s_bins[s_hist[s_hist_i]]--;
            else s_hist_n++;
            s_hist[s_hist_i] = (uint8_t)bin;
            s_hist_i = (s_hist_i + 1) % HIST;
            s_bins[bin]++;
            int want = s_hist_n * FLOOR_PCT / 100, acc = 0, b = 0;
            while (b < BINS - 1 && (acc += s_bins[b]) <= want) b++;
            s_floor = -120.0f + (b + 0.5f) * 0.5f;
        }
        float fl = s_floor;
        float m = db - fl;
        /* The peak holds 1 s, then falls 20 dB/s. */
        if (m >= s_peak) {
            s_peak = m;
            s_peak_steps = 0;
        } else if (++s_peak_steps > 1000 / 16) {
            s_peak = fmaxf(m, s_peak - 20.0f * 0.016f);
        }
    }
}

static float distance_loss(void)
{
    return 20.0f * log10f(100.0f / (float)s_dist_cm);
}

void muse_meter_get(muse_meter_t *m)
{
    float loss = distance_loss();
    m->level_db = s_level;
    m->floor_db = s_floor;
    m->margin_db = s_level - s_floor;
    m->peak_db = s_peak;
    m->inner_db = loss + MASKED_DB;
    m->outer_db = loss + INTELLIGIBLE_DB;
    m->asr_db = ASR_DB;
}

void muse_meter_set_distance_cm(int cm)
{
    s_dist_cm = cm < 1 ? 1 : cm > 100 ? 100 : cm;
}

int muse_meter_distance_cm(void) { return s_dist_cm; }
void muse_meter_set_shown(bool on) { s_shown = on; }
bool muse_meter_shown(void) { return s_shown; }

void muse_meter_log(void)
{
    muse_meter_t m;
    muse_meter_get(&m);
    ESP_LOGI(TAG, "meter %s dist=%dcm level=%.1f floor=%.1f margin=%+.1f peak=%+.1f asr=%+.0f inner=%+.1f outer=%+.1f",
             s_shown ? "on" : "off", s_dist_cm, m.level_db, m.floor_db, m.margin_db, m.peak_db, m.asr_db, m.inner_db,
             m.outer_db);
}

/* ---- The gauge (LVGL task) ----
 *
 * A thick arc along the screen's edge, just inside the mic ring, 270 degrees from bottom left over the top to bottom
 * right (the cat stays clear). Its track shows the four zones dimmed; the lit part grows from the start to the
 * level, in the colour of the zone it reaches; bold white bars mark the zones' limits; a grey tick holds the peak. The zones get the arc unevenly, so the
 * part you steer in is wide: blue (under the ASR floor) 20 %, green (safe) 40 %, amber 25 %, red 15 %.
 */

#define COLOR_LOW 0x4A90E2u     /* under the ASR floor */
#define COLOR_SAFE 0x34C759u    /* inside the inner limit */
#define COLOR_EDGE 0xFFB300u    /* between the limits */
#define COLOR_LOUD 0xE53935u    /* past the outer limit */
#define ARC_START 135           /* LVGL degrees: 0 at 3 o'clock, clockwise */
#define ARC_SWEEP 270
#define RED_SPAN_DB 10.0f       /* the red zone's travel past the outer limit */

static const float ZONE_END[4] = { 0.20f, 0.60f, 0.85f, 1.0f };
static const uint32_t ZONE_RGB[4] = { COLOR_LOW, COLOR_SAFE, COLOR_EDGE, COLOR_LOUD };

static lv_obj_t *s_track[4], *s_lit, *s_pk, *s_mark[3];
static int s_lit_deg = -1, s_pk_deg = -1;
static uint32_t s_lit_color;
static bool s_visible;
static float s_shown_db = 0;   /* the lit arc's dB: rises at once, falls 15 dB/s */
static uint32_t s_shown_at;

/* dB over the floor -> 0..1 along the arc: piecewise linear through the zones' limits. */
static float position(float db, const muse_meter_t *m)
{
    const float lim[5] = { 0.0f, m->asr_db, m->inner_db, m->outer_db, m->outer_db + RED_SPAN_DB };
    const float pos[5] = { 0.0f, ZONE_END[0], ZONE_END[1], ZONE_END[2], ZONE_END[3] };
    if (db <= lim[0]) return 0.0f;
    for (int i = 1; i < 5; i++) {
        if (db <= lim[i]) return pos[i - 1] + (pos[i] - pos[i - 1]) * (db - lim[i - 1]) / (lim[i] - lim[i - 1]);
    }
    return 1.0f;
}

static lv_obj_t *arc_obj(int d, int width, uint32_t rgb, lv_opa_t opa, int a0, int a1)
{
    lv_obj_t *o = lv_arc_create(lv_layer_top());
    lv_obj_remove_style(o, NULL, LV_PART_KNOB);
    lv_obj_remove_flag(o, LV_OBJ_FLAG_CLICKABLE | LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_set_size(o, d, d);
    lv_obj_center(o);
    lv_obj_set_style_pad_all(o, 0, 0);
    lv_obj_set_style_bg_opa(o, LV_OPA_TRANSP, 0);
    lv_obj_set_style_arc_width(o, width, LV_PART_MAIN);
    lv_obj_set_style_arc_width(o, width, LV_PART_INDICATOR);
    lv_obj_set_style_arc_rounded(o, false, LV_PART_MAIN);
    lv_obj_set_style_arc_rounded(o, false, LV_PART_INDICATOR);
    lv_obj_set_style_arc_color(o, lv_color_hex(rgb), LV_PART_MAIN);
    lv_obj_set_style_arc_opa(o, opa, LV_PART_MAIN);
    lv_obj_set_style_arc_color(o, lv_color_hex(rgb), LV_PART_INDICATOR);
    lv_obj_set_style_arc_opa(o, LV_OPA_COVER, LV_PART_INDICATOR);
    lv_arc_set_mode(o, LV_ARC_MODE_NORMAL);
    lv_arc_set_rotation(o, 0);
    lv_arc_set_bg_angles(o, a0, a1);
    lv_arc_set_angles(o, a0, a0);
    lv_obj_add_flag(o, LV_OBJ_FLAG_HIDDEN);
    return o;
}

static void build(void)
{
    lv_display_t *disp = lv_display_get_default();
    int w = lv_display_get_horizontal_resolution(disp), h = lv_display_get_vertical_resolution(disp);
    int s = w < h ? w : h;
    int ring = muse_mic_ring_width(w, h);
    int d = s - 2 * ring - 6;             /* just inside the mic ring */
    int width = s * 6 / 100;              /* 28 px at 466 */
    float a = ARC_START;
    for (int z = 0; z < 4; z++) {
        float b = ARC_START + ARC_SWEEP * ZONE_END[z];
        s_track[z] = arc_obj(d, width, ZONE_RGB[z], LV_OPA_30, (int)lroundf(a), (int)lroundf(b));
        a = b;
    }
    s_lit = arc_obj(d, width, COLOR_SAFE, LV_OPA_TRANSP, ARC_START, ARC_START + ARC_SWEEP);
    /* The peak: a light grey tick across the arc. */
    s_pk = arc_obj(d, width, 0xB0B0B0u, LV_OPA_TRANSP, ARC_START, ARC_START + ARC_SWEEP);
    /* The limits between the zones: bold white bars across the arc, reaching well inside it, over the lit part, so
     * where green ends shows while talking. */
    for (int z = 0; z < 3; z++) {
        int at = ARC_START + (int)lroundf(ARC_SWEEP * ZONE_END[z]);
        s_mark[z] = arc_obj(d, width + width * 3 / 4, 0xFFFFFFu, LV_OPA_TRANSP, ARC_START, ARC_START + ARC_SWEEP);
        lv_arc_set_angles(s_mark[z], at - 2, at + 2);
    }
}

static void set_visible(bool on)
{
    if (on == s_visible) return;
    s_visible = on;
    lv_obj_t *all[] = { s_track[0], s_track[1], s_track[2], s_track[3], s_lit, s_pk, s_mark[0], s_mark[1], s_mark[2] };
    for (size_t i = 0; i < sizeof(all) / sizeof(all[0]); i++) {
        if (on) lv_obj_remove_flag(all[i], LV_OBJ_FLAG_HIDDEN);
        else lv_obj_add_flag(all[i], LV_OBJ_FLAG_HIDDEN);
    }
}

void muse_meter_ui_tick(void)
{
    bool want = s_shown && muse_mic_ring_on();
    if (!s_lit) {
        if (!want) return;
        build();
    }
    set_visible(want);
    if (!want) return;
    muse_meter_t m;
    muse_meter_get(&m);
    /* Rises at once, falls 15 dB/s: steadier to steer by. */
    uint32_t now = lv_tick_get();
    float dt = lv_tick_diff(now, s_shown_at) / 1000.0f;
    s_shown_at = now;
    s_shown_db = m.margin_db >= s_shown_db ? m.margin_db : fmaxf(m.margin_db, s_shown_db - 15.0f * dt);

    float u = position(s_shown_db, &m);
    int deg = ARC_START + (int)lroundf(ARC_SWEEP * u);
    if (deg != s_lit_deg) {
        s_lit_deg = deg;
        lv_arc_set_angles(s_lit, ARC_START, deg);
    }
    uint32_t c = u <= ZONE_END[0] ? COLOR_LOW : u <= ZONE_END[1] ? COLOR_SAFE : u <= ZONE_END[2] ? COLOR_EDGE
                 : COLOR_LOUD;
    if (c != s_lit_color) {
        s_lit_color = c;
        lv_obj_set_style_arc_color(s_lit, lv_color_hex(c), LV_PART_INDICATOR);
    }
    int pk = ARC_START + (int)lroundf(ARC_SWEEP * position(m.peak_db, &m));
    if (pk != s_pk_deg) {
        s_pk_deg = pk;
        int p0 = pk - 1 < ARC_START ? ARC_START : pk - 1;
        lv_arc_set_angles(s_pk, p0, p0 + 3);
    }
}
