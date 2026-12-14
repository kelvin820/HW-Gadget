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

/*
 * The speaking-volume meter (debug image, 2026-12-12): is the voice quiet enough that nobody 1 m away follows it?
 *
 * No absolute calibration: speech and the room's noise come through the same mic, so the meter compares them.
 * The voice reaches a listener 1 m away 20*log10(1 m / d) quieter than the mic d from the mouth (26 dB at 5 cm),
 * and speech under the noise there by more than ~12 dB isn't followed; above ~-5 dB it starts to be. So, in dB
 * above the noise floor at the mic:
 *   inner limit = distance loss - 12   (inside it: safe)
 *   outer limit = distance loss - 5    (past it: people near can follow)
 *   ASR floor   = +5                   (under it: too quiet for the speech recogniser)
 * The level is the speech band (300 Hz - 4 kHz, one-pole each side) over 125 ms ("fast"), after the mic mix and the
 * high-pass and before noise suppression; the noise floor is their 20th percentile over the last 8 s the mic wasn't
 * capturing (frozen while talking into the box, so a long take can't raise it).
 *
 * On screen (muse_meter_ui_tick), while the mic captures: a thick arc gauge along the edge, its zones given the arc
 * unevenly so the green part is wide (muse_meter.c).
 */

/* muse_audio's reading task: n mono samples at MUSE_AUDIO_RATE, before noise suppression. */
void muse_meter_feed(const int16_t *mono, size_t n);

typedef struct {
    float level_db;    /* the speech band now, dBFS */
    float floor_db;    /* the noise floor, dBFS */
    float margin_db;   /* level - floor */
    float peak_db;     /* the margin's 1 s peak */
    float inner_db, outer_db, asr_db;   /* the limits, dB above the floor */
} muse_meter_t;
void muse_meter_get(muse_meter_t *m);

/* The mic's distance from the mouth, cm (default 5): sets the limits. */
void muse_meter_set_distance_cm(int cm);
int muse_meter_distance_cm(void);

/* The rings on screen while capturing (default on). */
void muse_meter_set_shown(bool on);
bool muse_meter_shown(void);

/* LVGL task, every frame: shows, updates or hides the rings. */
void muse_meter_ui_tick(void);

/* Logs the state on "mg.meter" (box.meter). */
void muse_meter_log(void);
