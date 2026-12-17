/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.openbukkit.embed;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Path;
import org.openbukkit.embed.ffi.HybridEntryFn;
import org.openbukkit.embed.ffi.HybridLifecycleFn;
import org.openbukkit.embed.ffi.HybridLoadFn;
import org.openbukkit.embed.ffi.HybridPluginInfo;
import org.openbukkit.embed.ffi.hybrid_h;

/** A loaded plugin library and its {@code HybridPluginInfo}. The library stays loaded. */
public final class Plugin {
    private final MemorySegment info;

    private Plugin(MemorySegment info) {
        this.info = info;
    }

    /** Loads a plugin library and reads its {@code HybridPluginInfo}. */
    public static Plugin open(Path library) {
        MemorySegment entry = SymbolLookup.libraryLookup(library, Arena.global())
                .find("hybrid_plugin_abi")
                .orElseThrow(() -> new IllegalArgumentException(library + ": no hybrid_plugin_abi"));
        MemorySegment info = HybridEntryFn.invoke(entry).reinterpret(HybridPluginInfo.sizeof());
        if (info.equals(MemorySegment.NULL) || HybridPluginInfo.abi_major(info) != Host.ABI_MAJOR) {
            throw new IllegalArgumentException(library + ": not a plugin library of ABI " + Host.ABI_MAJOR);
        }
        return new Plugin(info);
    }

    /** The plugin's {@code HybridPluginInfo}. */
    public MemorySegment info() {
        return info;
    }

    /** Runs the plugin's load hook with the host's root table under the given plugin id. */
    public void load(Host host, int id) {
        check("load", HybridLoadFn.invoke(HybridPluginInfo.load(info), host.root(), id));
    }

    /** Runs the plugin's enable hook; {@code ctx} is the host's context of the callback. */
    public void enable(MemorySegment ctx) {
        check("enable", HybridLifecycleFn.invoke(HybridPluginInfo.enable(info), ctx));
    }

    /** Runs the plugin's disable hook. */
    public void disable(MemorySegment ctx) {
        check("disable", HybridLifecycleFn.invoke(HybridPluginInfo.disable(info), ctx));
    }

    private static void check(String hook, int status) {
        if (status != hybrid_h.HYBRID_STATUS_OK()) {
            throw new IllegalStateException("the plugin's " + hook + " failed with status " + status);
        }
    }
}
