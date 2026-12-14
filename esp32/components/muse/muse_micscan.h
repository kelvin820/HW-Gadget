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
 * The two mic slots compared (box.mic scan, 2026-12-12): the next `seconds` of mic reads (the talk key held, the
 * speaker talking) are kept as the two slots before the mix, then analysed on the box and logged on "mg.micscan":
 *   - each slot's level (the louder half of the frames: speech, not the pauses);
 *   - the delay of slot 1 behind slot 0 (GCC-PHAT, fractional samples, in us and cm of path);
 *   - per band (100 Hz - 8 kHz): each slot's level, slot1 - slot0, and what averaging the two loses against the
 *     louder slot alone (a comb from the delay shows as notches there).
 * False when a scan is already running or there's no PSRAM for its buffer (8 s max, 512 KB).
 */
bool muse_micscan_start(int seconds);

/* muse_audio's reading task: n frames of the two slots, interleaved, before the mix. */
void muse_micscan_feed(const int16_t *stereo, size_t frames);
