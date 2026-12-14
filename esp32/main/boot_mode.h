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

/*
 * Two firmware images, one in each OTA slot: the standard Muse gadget (Wi-Fi)
 * and the BLE debug image (CONFIG_MUSE_BLE_DEBUG_IMAGE), which sends the talk
 * button's audio to a phone over musegadgets BLE and never touches Wi-Fi or
 * the Muse setup, so the standard image's pairing survives a round trip.
 *
 * Serial console (both images):
 *   >bootmode                        @bootmode <muse|debug> slot=<label> other=<label> <version>
 *   >bootmode=muse|debug|switch      boot the other slot and restart
 *
 * CONFIG_MUSE_BLE_DEBUG_AB (the 1.43C, no Muse): both slots hold debug builds,
 * the other one the previous build; >bootmode=prev|switch boots it. A build
 * booted that way stays pending until its boot is healthy (main/app.c).
 */

/* "muse" or "debug": which image is running. */
const char *boot_mode_name(void);

/* The console word above; false if the line isn't one. */
bool boot_mode_console(const char *line);

/* Boot the other slot (it must hold an image) and restart, from a task of its own; false if it couldn't start. */
bool boot_mode_switch(void);
