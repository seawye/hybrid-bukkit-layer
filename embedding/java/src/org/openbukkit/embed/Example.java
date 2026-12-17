/*
 * Example host: loads a plugin library, offers it hybrid.lifecycle with its data folder, runs
 * its load, enable and disable hooks and stops. Usage: java Example <plugin library>
 * SPDX-License-Identifier: Apache-2.0
 */
package org.openbukkit.embed;

import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import org.openbukkit.embed.ffi.HybridLifecycle;
import org.openbukkit.embed.ffi.hybrid_h;

/** Runs a plugin library's hooks once. */
public final class Example {
    private Example() {}

    public static void main(String[] args) {
        try (Host host =
                new Host((plugin, level, message) -> System.out.println("[plugin " + plugin + "] " + message))) {
            MemorySegment lifecycle = host.table(HybridLifecycle.layout());
            short major = (short) hybrid_h.HYBRID_LIFECYCLE_MAJOR();
            HybridLifecycle.major(lifecycle, major);
            HybridLifecycle.data_dir(
                    lifecycle,
                    HybridLifecycle.data_dir.allocate(
                            (plugin, out) -> Host.writeText(out, "plugins/hello/"), host.arena()));
            host.provide("hybrid.lifecycle", major, (short) 0, lifecycle);
            Plugin plugin = Plugin.open(Path.of(args[0]));
            plugin.load(host, 1);
            plugin.enable(MemorySegment.NULL);
            plugin.disable(MemorySegment.NULL);
        }
        System.out.println("host stopped");
    }
}
