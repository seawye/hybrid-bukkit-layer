// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.MemorySegment;
import org.bukkit.World;
import org.bukkit.block.structure.Mirror;
import org.bukkit.block.structure.StructureRotation;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridStructures;
import org.openbukkit.jvm.Native;

/**
 * Structure templates through {@code hybrid.structures}: a template is placed into a world and
 * copied from one in a single call each, by the server's own structure placement. Without the
 * interface ({@link #on} false) {@link VStructures} places and fills block by block.
 */
final class StructuresApi {
    private StructuresApi() {}

    /**
     * The JVM option {@code -Dopenbukkit.structures=blocks} keeps the block-by-block path even on
     * servers with {@code hybrid.structures} (to compare both paths).
     */
    private static final boolean BLOCKS_ONLY = "blocks".equals(System.getProperty("openbukkit.structures"));

    /** Whether the server places and captures templates ({@code hybrid.structures}). */
    static boolean on() {
        return !BLOCKS_ONLY && HybridStructures.available();
    }

    /** A template handle of structure NBT (gzip or not). */
    static long load(byte[] nbt) {
        var s = Native.scratch();
        MemorySegment out = s.alloc(Long.BYTES);
        Ctx.check(HybridStructures.load(Native.plugin, ClientApi.bytes(s, nbt), out), "Structure load");
        return out.get(JAVA_LONG, 0);
    }

    /** The structure NBT of a template handle (gzip compressed). */
    static byte[] save(long template) {
        var s = Native.scratch();
        Ctx.check(HybridStructures.save(Native.plugin, template, Native.sink(s)), "Structure save");
        return Native.sunkBytes();
    }

    /** The structure NBT (gzip) of the template the server knows by a key; null for none. */
    static byte[] find(String key) {
        var s = Native.scratch();
        MemorySegment out = s.alloc(Long.BYTES);
        int status = HybridStructures.find(Native.plugin, s.str(key), out);
        if (status == HybridCore.status.NOT_FOUND) return null;
        Ctx.check(status, "Structure lookup");
        long template = out.get(JAVA_LONG, 0);
        try {
            return save(template);
        } finally {
            release(template);
        }
    }

    /** Registers a template in the server under a key (not saved); a 0 handle is skipped. */
    static void store(String key, long template) {
        if (template != 0) {
            var s = Native.scratch();
            Ctx.check(HybridStructures.store(Native.plugin, s.str(key), template, 0), "Structure registration");
        }
    }

    /** Drops the server's registration of a key (the file stays). */
    static void forget(String key) {
        var s = Native.scratch();
        Ctx.check(HybridStructures.forget(Native.plugin, s.str(key), 0), "Structure removal");
    }

    static void release(long template) {
        if (template != 0) {
            HybridStructures.release(Native.plugin, template);
        }
    }

    /** Places a nonempty template at a block position. */
    static void place(
            World world,
            long template,
            int x,
            int y,
            int z,
            StructureRotation rotation,
            Mirror mirror,
            float integrity,
            long seed,
            int palette,
            boolean entities) {
        var s = Native.scratch();
        MemorySegment spec = s.alloc(HybridStructures.PlaceSpec.SIZE);
        spec.set(JAVA_INT, HybridStructures.PlaceSpec.size, (int) HybridStructures.PlaceSpec.SIZE);
        MemorySegment.copy(s.pos(x, y, z), 0, spec, HybridStructures.PlaceSpec.pos, HybridCore.BlockPos.SIZE);
        // Bukkit's enums are in the order of the interface's codes.
        spec.set(JAVA_INT, HybridStructures.PlaceSpec.rotation, rotation.ordinal());
        spec.set(JAVA_INT, HybridStructures.PlaceSpec.mirror, mirror.ordinal());
        spec.set(JAVA_FLOAT, HybridStructures.PlaceSpec.integrity, integrity);
        spec.set(JAVA_LONG, HybridStructures.PlaceSpec.seed, seed);
        spec.set(JAVA_INT, HybridStructures.PlaceSpec.flags, entities ? HybridStructures.place_flag.ENTITIES : 0);
        spec.set(JAVA_INT, HybridStructures.PlaceSpec.palette, palette);
        MemorySegment out = s.alloc(Integer.BYTES);
        Ctx.check(HybridStructures.place(Ctx.current(), world(s, world), template, spec, out), "Structure.place");
        if (out.get(JAVA_INT, 0) == 0) throw new IllegalStateException("Structure was not placed");
    }

    /**
     * A template of the box from {@code (x, y, z)} with the size {@code (sx, sy, sz)}, entities
     * included on request.
     */
    static long capture(World world, int x, int y, int z, int sx, int sy, int sz, boolean entities) {
        var s = Native.scratch();
        MemorySegment box = s.alloc(HybridCore.BlockBox.SIZE);
        MemorySegment.copy(s.pos(x, y, z), 0, box, HybridCore.BlockBox.min, HybridCore.BlockPos.SIZE);
        MemorySegment.copy(
                s.pos(x + sx - 1, y + sy - 1, z + sz - 1), 0, box, HybridCore.BlockBox.max, HybridCore.BlockPos.SIZE);
        MemorySegment out = s.alloc(Long.BYTES);
        int flags = entities ? HybridStructures.capture_flag.ENTITIES : 0;
        Ctx.check(HybridStructures.capture(Ctx.current(), world(s, world), box, flags, out), "Structure capture");
        return out.get(JAVA_LONG, 0);
    }

    private static MemorySegment world(Native.Scratch s, World world) {
        return s.world(Api.handle(((VWorld) world).id));
    }
}
