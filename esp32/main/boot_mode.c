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

#include "boot_mode.h"

#include <stdio.h>
#include <string.h>

#include "esp_log.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "sdkconfig.h"

static const char *TAG = "boot_mode";

const char *boot_mode_name(void) {
#if CONFIG_MUSE_BLE_DEBUG_IMAGE
    return "debug";
#else
    return "muse";
#endif
}

/* The slot that isn't running: where the other image lives. */
static const esp_partition_t *other_slot(void) {
    return esp_ota_get_next_update_partition(NULL);
}

static void report(void) {
    const esp_partition_t *run = esp_ota_get_running_partition();
    const esp_partition_t *other = other_slot();
    esp_app_desc_t desc;
    bool other_ok = other && esp_ota_get_partition_description(other, &desc) == ESP_OK;
    printf("@bootmode %s slot=%s other=%s %s\n", boot_mode_name(), run ? run->label : "?",
           other ? other->label : "none", other_ok ? desc.version : "(empty)");
    fflush(stdout);
}

/* esp_ota_set_boot_partition verifies the image (its signature too, secure boot v2): more stack than the console
 * task has (it overflowed muse_serial's), so the switch runs in its own task, internal RAM because it reads flash. */
#define SWITCH_STACK 8192

static void switch_task(void *arg) {
    const esp_partition_t *other = arg;
    esp_app_desc_t desc;
    esp_err_t err = esp_ota_get_partition_description(other, &desc);
    if (err == ESP_OK) err = esp_ota_set_boot_partition(other);
    if (err != ESP_OK) {
        printf("@bootmode error %s\n", esp_err_to_name(err));
        fflush(stdout);
        vTaskDelete(NULL);
        return;
    }
    printf("@bootmode switching to %s (%s), restarting\n", other->label, desc.version);
    fflush(stdout);
    ESP_LOGW(TAG, "boot slot set to %s; restarting", other->label);
    vTaskDelay(pdMS_TO_TICKS(200));   // let the line reach the console
    esp_restart();
}

bool boot_mode_switch(void) {
    const esp_partition_t *other = other_slot();
    esp_app_desc_t desc;
    if (!other || esp_ota_get_partition_description(other, &desc) != ESP_OK) {
        printf("@bootmode error no image in the other slot\n");
        fflush(stdout);
        return false;
    }
    if (xTaskCreate(switch_task, "boot_mode", SWITCH_STACK, (void *)other, 5, NULL) != pdPASS) {
        printf("@bootmode error no memory for the switch task\n");
        fflush(stdout);
        return false;
    }
    return true;
}

bool boot_mode_console(const char *line) {
    if (strncmp(line, "bootmode", 8) != 0) return false;
    const char *arg = line + 8;
    if (!*arg) {
        report();
        return true;
    }
    if (*arg != '=') return false;
    arg++;
#if CONFIG_MUSE_BLE_DEBUG_AB
    /* Both slots hold debug builds: "prev" (or "switch") boots the other one. */
    if (!strcmp(arg, "prev") || !strcmp(arg, "switch")) {
        boot_mode_switch();
    } else {
        printf("@bootmode error no Muse image on this box: use prev or switch\n");
        fflush(stdout);
    }
    return true;
#endif
    bool known = !strcmp(arg, "muse") || !strcmp(arg, "debug");
    if (!strcmp(arg, "switch") || (known && strcmp(arg, boot_mode_name()) != 0)) {
        boot_mode_switch();
    } else if (known) {
        report();   // already running it
    } else {
        printf("@bootmode error use muse, debug or switch\n");
        fflush(stdout);
    }
    return true;
}
