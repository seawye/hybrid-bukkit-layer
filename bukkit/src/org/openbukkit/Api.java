// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.MemorySegment;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/**
 * Helpers around the plugin ABI calls the layer makes in many places: keys, world handles,
 * item stack handles, property values and string results.
 */
public final class Api {
    private Api() {}

    private static final ConcurrentHashMap<String, Integer> KEYS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, String> NAMES = new ConcurrentHashMap<>();

    /** The key of a namespaced name ({@code stone} is {@code minecraft:stone}); 0 when it is no resource location. */
    public static int key(String name) {
        Integer cached = KEYS.get(name);
        if (cached != null) {
            return cached;
        }
        var s = Native.scratchKept();
        MemorySegment out = s.alloc(4);
        int key = HybridData.key(Native.plugin, s.str(name), out) == HybridCore.status.OK ? out.get(JAVA_INT, 0) : 0;
        if (key != 0) {
            KEYS.put(name, key);
            remember(key, name.contains(":") ? name : "minecraft:" + name);
        }
        return key;
    }

    /** The name of a key, e.g. {@code minecraft:zombie}; null for none. */
    public static String keyName(int key) {
        if (key == 0) {
            return null;
        }
        String[] known = names;
        String cached = key > 0 && key < known.length ? known[key] : NAMES.get(key);
        if (cached != null) {
            return cached;
        }
        String name = Native.readString(buf -> HybridData.key_name(Native.plugin, key, buf));
        if (name != null) {
            remember(key, name);
        }
        return name;
    }

    /**
     * Names of keys up to {@link #DENSE_KEYS} by key: the server counts keys up from 1, so the
     * names the events read come from an array, without boxing or hashing; larger keys go to
     * {@link #NAMES}. Grown by copy; a reader that sees the old array asks again.
     */
    private static volatile String[] names = new String[256];

    private static final int DENSE_KEYS = 1 << 16;

    private static synchronized void remember(int key, String name) {
        if (key <= 0 || key >= DENSE_KEYS) {
            NAMES.put(key, name);
            return;
        }
        String[] known = names;
        if (key >= known.length) {
            known = java.util.Arrays.copyOf(known, Math.min(DENSE_KEYS, Math.max(key + 1, known.length * 2)));
            known[key] = name;
            names = known;
        } else {
            known[key] = name;
        }
    }

    // ----- World handles

    private static volatile long[] handles = new long[0];

    /** The current handle of the world with this index (packed: generation in the high half). */
    public static long handle(int index) {
        long[] known = handles;
        if (index >= 0 && index < known.length && known[index] != -1) {
            return known[index];
        }
        refreshWorlds();
        known = handles;
        if (index < 0 || index >= known.length || known[index] == -1) {
            throw new IllegalStateException("Missing world handle " + index);
        }
        return known[index];
    }

    /** Reads the loaded worlds' handles again (a world was loaded or unloaded). */
    public static synchronized void refreshWorlds() {
        if (Native.host.byteSize() == 0) {
            return;
        }
        handles = readWorlds();
    }

    static long[] readWorlds() {
        long[] next = new long[Math.max(handles.length, 8)];
        java.util.Arrays.fill(next, -1);
        long[][] box = {next};
        int status = Native.forEach(sink -> HybridWorlds.list(Native.plugin, sink), item -> {
            long h = Native.handle(item, 0);
            int i = Native.index(h);
            if (i >= box[0].length) {
                long[] grown = java.util.Arrays.copyOf(box[0], i + 8);
                java.util.Arrays.fill(grown, box[0].length, grown.length, -1);
                box[0] = grown;
            }
            box[0][i] = h;
        });
        Ctx.check(status, "Server world handles");
        return box[0];
    }

    static synchronized void publishWorlds(long[] current) {
        handles = current;
    }

    static synchronized void forgetWorld(long handle) {
        int id = Native.index(handle);
        if (id < handles.length && handles[id] == handle) {
            long[] next = handles.clone();
            next[id] = -1;
            handles = next;
        }
    }

    /** A {@code WorldHandle} record of the world with this index, in the thread's scratch. */
    public static MemorySegment world(int index) {
        return Native.scratchKept().world(handle(index));
    }

    // ----- Item stacks: handles the host owns; the layer's item model reads and writes SNBT.

    /** A new stack handle from SNBT; 0 (the empty stack) for empty or unreadable text. */
    public static long stack(String snbt) {
        if (snbt == null || snbt.isEmpty()) {
            return HybridCore.item_stack.EMPTY;
        }
        var s = Native.scratchKept();
        MemorySegment out = s.alloc(8);
        return HybridItems.from_snbt(Native.plugin, s.str(snbt), out) == HybridCore.status.OK
                ? out.get(JAVA_LONG, 0)
                : HybridCore.item_stack.EMPTY;
    }

    static long inventoryStack(String snbt) {
        if (snbt == null || snbt.isEmpty() || snbt.equals("{}")) return HybridCore.item_stack.EMPTY;
        var s = Native.scratchKept();
        MemorySegment out = s.alloc(8);
        MenuStates.checkInventory(HybridItems.from_snbt(Native.plugin, s.str(snbt), out), "Inventory item");
        long stack = out.get(JAVA_LONG, 0);
        if (stack == HybridCore.item_stack.EMPTY)
            MenuStates.checkInventory(HybridCore.status.INVALID_ARGUMENT, "Inventory item");
        return stack;
    }

    static String takeInventory(long stack) {
        String text = take(stack);
        if (stack != HybridCore.item_stack.EMPTY && text.isEmpty())
            MenuStates.checkInventory(HybridCore.status.ERROR, "Inventory item");
        return text;
    }

    /** The SNBT of a stack handle; empty for the empty stack. */
    public static String snbt(long stack) {
        if (stack == HybridCore.item_stack.EMPTY) {
            return "";
        }
        String text = Native.readString(buf -> HybridItems.to_snbt(Native.plugin, stack, buf));
        return text == null ? "" : text;
    }

    /** Releases a stack handle the layer got from the host. */
    public static void release(long stack) {
        if (stack != HybridCore.item_stack.EMPTY) {
            HybridItems.release(Native.plugin, stack);
        }
    }

    /** The SNBT of a stack handle, then releases it. */
    public static String take(long stack) {
        try {
            return snbt(stack);
        } finally {
            release(stack);
        }
    }

    // ----- Events

    /**
     * Subscribes {@code run} (an {@code EventFn} upcall) to native events of {@code kind};
     * throws when the host refuses. Returns the handler id.
     */
    public static long subscribe(int kind, int priority, int flags, MemorySegment run, MemorySegment user) {
        var s = Native.scratchKept();
        MemorySegment spec = s.alloc(HybridEvents.SubscribeSpec.SIZE);
        spec.fill((byte) 0);
        spec.set(JAVA_INT, HybridEvents.SubscribeSpec.size, (int) HybridEvents.SubscribeSpec.SIZE);
        spec.set(JAVA_INT, HybridEvents.SubscribeSpec.kind, kind);
        spec.set(JAVA_INT, HybridEvents.SubscribeSpec.priority, priority);
        spec.set(JAVA_INT, HybridEvents.SubscribeSpec.flags, flags);
        spec.set(ADDRESS, HybridEvents.SubscribeSpec.run, run);
        spec.set(ADDRESS, HybridEvents.SubscribeSpec.user, user);
        MemorySegment out = s.alloc(8);
        Ctx.check(HybridEvents.subscribe(Native.plugin, spec, out), "subscribe");
        return out.get(JAVA_LONG, 0);
    }

    // ----- Access lists

    /**
     * Adds or removes an entry of an access list ({@code HybridServer.access_list}), as the
     * {@code /op}, {@code /whitelist} and {@code /ban} commands do; the call's status.
     */
    public static int accessSet(int list, UUID player, String name, boolean add, String reason) {
        var s = Native.scratchKept();
        MemorySegment entry = s.alloc(HybridServer.AccessEntry.SIZE);
        entry.fill((byte) 0);
        entry.set(JAVA_INT, HybridServer.AccessEntry.size, (int) HybridServer.AccessEntry.SIZE);
        entry.set(JAVA_INT, HybridServer.AccessEntry.list, list);
        entry.asSlice(HybridServer.AccessEntry.player, HybridCore.Uuid.SIZE).copyFrom(s.uuid(player));
        entry.asSlice(HybridServer.AccessEntry.name, HybridCore.Str.SIZE).copyFrom(s.str(name == null ? "" : name));
        entry.asSlice(HybridServer.AccessEntry.reason, HybridCore.Str.SIZE).copyFrom(s.str(reason == null ? "" : reason));
        return HybridServer.access_set(Native.plugin, entry, add ? 1 : 0);
    }

    // ----- Values

    /** A {@code Value} record as a number (floats, integers and booleans). */
    public static double number(MemorySegment value) {
        return switch (value.get(JAVA_INT, HybridCore.Value.tag)) {
            case HybridCore.value_tag.FLOAT -> value.get(JAVA_DOUBLE, HybridCore.Value.f);
            case HybridCore.value_tag.INT, HybridCore.value_tag.BOOL -> value.get(JAVA_LONG, HybridCore.Value.i);
            default -> 0;
        };
    }

    /** A {@code Value} record holding a float. */
    public static MemorySegment floatValue(double v) {
        MemorySegment rec = Native.scratchKept().alloc(HybridCore.Value.SIZE);
        rec.fill((byte) 0);
        rec.set(JAVA_INT, HybridCore.Value.tag, HybridCore.value_tag.FLOAT);
        rec.set(JAVA_DOUBLE, HybridCore.Value.f, v);
        rec.set(JAVA_LONG, HybridCore.Value.i, (long) v);
        return rec;
    }

    /** An entity property as a number; {@code status[0]} gets the call's status. */
    public static double prop(UUID entity, int prop, int[] status) {
        var s = Native.scratchKept();
        MemorySegment out = s.alloc(HybridCore.Value.SIZE);
        int st = HybridEntities.get(Ctx.current(), s.uuid(entity), prop, out);
        if (status != null) {
            status[0] = st;
        }
        return st == HybridCore.status.OK ? number(out) : 0;
    }

    /** Sets an entity property to a number; the call's status. */
    public static int setProp(UUID entity, int prop, double value) {
        var s = Native.scratchKept();
        return HybridEntities.set(Ctx.current(), s.uuid(entity), prop, floatValue(value));
    }

    /** A plain or JSON text record. */
    public static MemorySegment text(String text, boolean json) {
        return Native.scratchKept().text(text, json ? HybridCore.text_format.JSON : HybridCore.text_format.PLAIN);
    }

    /** An empty {@code Str}-sized address for unused record fields. */
    static void clearStr(MemorySegment rec, long offset) {
        rec.set(ADDRESS, offset + HybridCore.Str.ptr, MemorySegment.NULL);
        rec.set(JAVA_LONG, offset + HybridCore.Str.len, 0);
    }
}
