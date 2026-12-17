// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_INT;

import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridData;
import org.openbukkit.jvm.Native;

/**
 * What the server is ({@code data.game}, data 1.8): the Minecraft version, data and protocol version, and the
 * server software's name and version. Read once; a server without it, or a value it leaves empty, gets
 * Hybrid's.
 */
record ServerGame(String minecraft, int dataVersion, int protocol, String brand, String version) {
    private static final ServerGame HYBRID = new ServerGame("26.4", 5136, 778, "Hybrid", "");

    /** The server's answer, read on first use. */
    static ServerGame get() {
        return Holder.GAME;
    }

    private static final class Holder {
        static final ServerGame GAME = read();
    }

    private static ServerGame read() {
        ServerGame[] found = {null};
        try {
            Native.scratch();
            int status = Native.forEach(
                    sink -> HybridData.game(Native.plugin, sink),
                    item -> found[0] = new ServerGame(
                            Native.string(item.asSlice(HybridData.GameInfo.minecraft, HybridCore.Str.SIZE)),
                            item.get(JAVA_INT, HybridData.GameInfo.data_version),
                            item.get(JAVA_INT, HybridData.GameInfo.protocol),
                            Native.string(item.asSlice(HybridData.GameInfo.brand, HybridCore.Str.SIZE)),
                            Native.string(item.asSlice(HybridData.GameInfo.version, HybridCore.Str.SIZE))));
            if (status != HybridCore.status.OK || found[0] == null) {
                return HYBRID;
            }
        } catch (UnsupportedOperationException e) {
            // A server before data 1.8, or no server (the self test).
            return HYBRID;
        }
        ServerGame g = found[0];
        return new ServerGame(
                g.minecraft.isEmpty() ? HYBRID.minecraft : g.minecraft,
                g.dataVersion > 0 ? g.dataVersion : HYBRID.dataVersion,
                g.protocol > 0 ? g.protocol : HYBRID.protocol,
                g.brand.isEmpty() ? HYBRID.brand : g.brand,
                g.version);
    }
}
