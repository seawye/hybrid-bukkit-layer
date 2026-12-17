/* SPDX-License-Identifier: Apache-2.0 */
#include <stdlib.h>
#include <string.h>

#include "_cgo_export.h"
#include "shim.h"

#if defined(_WIN32)
#include <windows.h>
#else
#include <dlfcn.h>
#endif

static _Thread_local char *ob_error;

void ob_set_error(const char *message) {
    free(ob_error);
    ob_error = message ? strdup(message) : NULL;
}

void ob_clear_error(void) { ob_set_error(NULL); }

static HybridStatus ob_last_error(HybridStrBuf *out) {
    if (ob_error == NULL) {
        return HYBRID_STATUS_NOT_FOUND;
    }
    size_t len = strlen(ob_error);
    out->len = len;
    if (len > out->cap) {
        return HYBRID_STATUS_BUFFER_TOO_SMALL;
    }
    memcpy(out->ptr, ob_error, len);
    return HYBRID_STATUS_OK;
}

/* Stands in for every function a host does not implement. It ignores its arguments, which is
 * safe for every C calling convention of the supported targets: the caller passes and removes
 * them, and every interface function returns its status the same way. */
static HybridStatus ob_unsupported(void) {
    ob_set_error("not implemented by this host");
    return HYBRID_STATUS_UNSUPPORTED;
}

void ob_fill_unsupported(void *table) {
    unsigned char *t = table;
    uint32_t size;
    memcpy(&size, t, sizeof size);
    HybridStatus (*stub)(void) = ob_unsupported;
    for (size_t at = 8; at + sizeof stub <= size; at += sizeof stub) {
        void (*slot)(void);
        memcpy(&slot, t + at, sizeof slot);
        if (slot == NULL) {
            memcpy(t + at, &stub, sizeof stub);
        }
    }
}

HybridHostRoot *ob_root_new(uint16_t abi_minor) {
    HybridHostRoot *root = calloc(1, sizeof *root);
    if (root == NULL) {
        return NULL;
    }
    root->size = sizeof *root;
    root->abi_major = 1;
    root->abi_minor = abi_minor;
    root->interface = (const void *(*)(HybridPluginId, HybridStr, uint16_t, uint16_t, uint16_t *))goSoulInterface;
    root->log = goSoulLog;
    root->last_error = ob_last_error;
    return root;
}

const HybridPluginInfo *ob_open(const char *path, const char **error) {
#if defined(_WIN32)
    HMODULE lib = LoadLibraryA(path);
    HybridEntryFn entry = lib ? (HybridEntryFn)(void (*)(void))GetProcAddress(lib, "hybrid_plugin_abi") : NULL;
    *error = entry ? NULL : "cannot load the library or find hybrid_plugin_abi";
#else
    void *lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    HybridEntryFn entry = NULL;
    if (lib != NULL) {
        *(void **)&entry = dlsym(lib, "hybrid_plugin_abi");
    }
    *error = entry ? NULL : dlerror();
#endif
    return entry ? entry() : NULL;
}

HybridStatus ob_load(const HybridPluginInfo *info, const HybridHostRoot *root, HybridPluginId plugin) {
    return info->load(root, plugin);
}

HybridStatus ob_lifecycle(HybridLifecycleFn hook, HybridContext *ctx) { return hook(ctx); }
