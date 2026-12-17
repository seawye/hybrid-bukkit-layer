/* A minimal plugin library for the example hosts: logs from its hooks and reads its data
 * folder through the host's `hybrid.lifecycle` table. Build it as a shared library:
 * cc -shared -fPIC -I../include -o libhello.so hello.c */
/* SPDX-License-Identifier: Apache-2.0 */
#include <string.h>

#include "hybrid.h"

#if defined(_WIN32)
#define HELLO_EXPORT __declspec(dllexport)
#else
#define HELLO_EXPORT __attribute__((visibility("default")))
#endif

static const HybridHostRoot *root;
static HybridPluginId self;

static HybridStr str(const char *s) {
    HybridStr out = {(const uint8_t *)s, strlen(s)};
    return out;
}

static void say(const char *message) { root->log(self, HYBRID_LOG_LEVEL_INFO, str(message)); }

static HybridStatus load(const HybridHostRoot *host, HybridPluginId plugin) {
    root = host;
    self = plugin;
    say("hello from load");
    const HybridLifecycle *life = root->interface(plugin, str(HYBRID_LIFECYCLE_NAME), HYBRID_LIFECYCLE_MAJOR, 0, NULL);
    if (life == NULL) {
        say("the host has no hybrid.lifecycle");
        return HYBRID_STATUS_ERROR;
    }
    char dir[256];
    HybridStrBuf out = {(uint8_t *)dir, sizeof dir - 1, 0};
    if (life->data_dir(plugin, &out) != HYBRID_STATUS_OK || out.len > out.cap) {
        say("no data folder");
        return HYBRID_STATUS_ERROR;
    }
    char line[300] = "data folder: ";
    dir[out.len] = 0;
    strncat(line, dir, sizeof line - strlen(line) - 1);
    say(line);
    return HYBRID_STATUS_OK;
}

static HybridStatus enable(HybridContext *ctx) {
    (void)ctx;
    say("enabled");
    return HYBRID_STATUS_OK;
}

static HybridStatus disable(HybridContext *ctx) {
    (void)ctx;
    say("disabled");
    return HYBRID_STATUS_OK;
}

static HybridPluginInfo info;

HELLO_EXPORT const HybridPluginInfo *hybrid_plugin_abi(void) {
    info.size = sizeof info;
    info.abi_major = 1;
    info.abi_minor = 0;
    info.panic_strategy = HYBRID_PANIC_STRATEGY_UNWIND;
    info.sdk_version = str("hello-c");
    info.target = str("native");
    info.load = load;
    info.enable = enable;
    info.disable = disable;
    return &info;
}
