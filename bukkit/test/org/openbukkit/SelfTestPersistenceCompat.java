// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

/** The same black-box contracts run against the bridge and an official server's containers. */
public final class SelfTestPersistenceCompat {
    private SelfTestPersistenceCompat() {}

    private static final NamespacedKey KEY = new NamespacedKey("test", "value");
    private static final NamespacedKey OTHER = new NamespacedKey("test", "other");
    private static int passed;
    private static int failed;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException");
    }

    private static void test(String name, Runnable action) {
        try {
            action.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable failure) {
            failed++;
            System.out.println("FAIL " + name + ": " + failure);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes", "deprecation"})
    private static void contracts(Supplier<PersistentDataContainer> factory) {
        var types = List.of(
                PersistentDataType.BYTE,
                PersistentDataType.SHORT,
                PersistentDataType.INTEGER,
                PersistentDataType.LONG,
                PersistentDataType.FLOAT,
                PersistentDataType.DOUBLE);
        Number[] numbers = {(byte) 7, (short) 300, 70000, 5000000000L, 1.25f, 2.5d};
        for (int i = 0; i < types.size(); i++) {
            final int index = i;
            test("numeric primitive identity " + i, () -> {
                PersistentDataContainer data = factory.get();
                data.set(KEY, (PersistentDataType) types.get(index), numbers[index]);
                for (int j = 0; j < types.size(); j++) {
                    PersistentDataType type = types.get(j);
                    check(data.has(KEY, type) == (index == j), "has must match exact NBT numeric type " + j);
                    if (index == j) check(numbers[index].equals(data.get(KEY, type)), "value preserved");
                    else rejects(() -> data.get(KEY, type));
                }
            });
        }
        test("getOrDefault rejects existing wrong type", () -> {
            var data = factory.get();
            data.set(KEY, PersistentDataType.STRING, "text");
            rejects(() -> data.getOrDefault(KEY, PersistentDataType.INTEGER, 4));
            check(data.getOrDefault(OTHER, PersistentDataType.INTEGER, 4) == 4, "missing key defaults");
        });
        test("boolean uses byte primitive", () -> {
            var data = factory.get();
            data.set(KEY, PersistentDataType.BOOLEAN, true);
            check(data.has(KEY, PersistentDataType.BYTE), "boolean is a byte");
            check(!data.has(KEY, PersistentDataType.INTEGER), "boolean is not an integer");
            check(data.get(KEY, PersistentDataType.BYTE) == 1, "true stored as one");
        });
        test("primitive array snapshots on set and get", () -> {
            var data = factory.get();
            byte[] bytes = {1};
            int[] ints = {2};
            long[] longs = {3};
            data.set(KEY, PersistentDataType.BYTE_ARRAY, bytes);
            bytes[0] = 9;
            check(data.get(KEY, PersistentDataType.BYTE_ARRAY)[0] == 1, "byte set snapshot");
            data.get(KEY, PersistentDataType.BYTE_ARRAY)[0] = 8;
            check(data.get(KEY, PersistentDataType.BYTE_ARRAY)[0] == 1, "byte get snapshot");
            data.set(KEY, PersistentDataType.INTEGER_ARRAY, ints);
            ints[0] = 9;
            data.get(KEY, PersistentDataType.INTEGER_ARRAY)[0] = 8;
            check(data.get(KEY, PersistentDataType.INTEGER_ARRAY)[0] == 2, "int snapshot");
            data.set(KEY, PersistentDataType.LONG_ARRAY, longs);
            longs[0] = 9;
            data.get(KEY, PersistentDataType.LONG_ARRAY)[0] = 8;
            check(data.get(KEY, PersistentDataType.LONG_ARRAY)[0] == 3, "long snapshot");
        });
        test("nested container snapshots on set and get", () -> {
            var data = factory.get();
            var child = factory.get();
            child.set(OTHER, PersistentDataType.INTEGER, 1);
            data.set(KEY, PersistentDataType.TAG_CONTAINER, child);
            child.set(OTHER, PersistentDataType.INTEGER, 2);
            check(
                    data.get(KEY, PersistentDataType.TAG_CONTAINER).get(OTHER, PersistentDataType.INTEGER) == 1,
                    "set snapshots nested entries");
            data.get(KEY, PersistentDataType.TAG_CONTAINER).set(OTHER, PersistentDataType.INTEGER, 3);
            check(
                    data.get(KEY, PersistentDataType.TAG_CONTAINER).get(OTHER, PersistentDataType.INTEGER) == 1,
                    "get snapshots nested entries");
        });
        test("lists retain element primitive identity", () -> {
            var data = factory.get();
            var list = new ArrayList<>(List.of(1, 2));
            data.set(KEY, PersistentDataType.LIST.integers(), list);
            list.set(0, 9);
            check(data.get(KEY, PersistentDataType.LIST.integers()).equals(List.of(1, 2)), "list set snapshot");
            check(!data.has(KEY, PersistentDataType.LIST.strings()), "wrong element type is absent");
            rejects(() -> data.get(KEY, PersistentDataType.LIST.strings()));
            try {
                data.get(KEY, PersistentDataType.LIST.integers()).set(0, 8);
            } catch (UnsupportedOperationException allowed) {
                // The API may expose an immutable snapshot.
            }
            check(data.get(KEY, PersistentDataType.LIST.integers()).equals(List.of(1, 2)), "list get snapshot");
        });
        test("nested container lists survive binary round trip", () -> {
            try {
                var data = factory.get();
                var child = factory.get();
                child.set(OTHER, PersistentDataType.INTEGER, 12);
                data.set(KEY, PersistentDataType.LIST.dataContainers(), List.of(child));
                var restored = factory.get();
                restored.readFromBytes(data.serializeToBytes(), true);
                check(
                        restored.get(KEY, PersistentDataType.LIST.dataContainers())
                                        .getFirst()
                                        .get(OTHER, PersistentDataType.INTEGER)
                                == 12,
                        "nested list round trip");
                check(
                        restored.get(KEY, PersistentDataType.TAG_CONTAINER_ARRAY)[0].get(
                                        OTHER, PersistentDataType.INTEGER)
                                == 12,
                        "legacy array round trip");
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        test("legacy container arrays are typed container lists", () -> {
            var data = factory.get();
            var child = factory.get();
            child.set(OTHER, PersistentDataType.INTEGER, 5);
            data.set(KEY, PersistentDataType.TAG_CONTAINER_ARRAY, new PersistentDataContainer[] {child});
            check(data.has(KEY, PersistentDataType.LIST.dataContainers()), "same NBT list tag");
            check(
                    data.get(KEY, PersistentDataType.LIST.dataContainers())
                                    .getFirst()
                                    .get(OTHER, PersistentDataType.INTEGER)
                            == 5,
                    "array accessible as typed list");
        });
        test("equality and hash ignore insertion order", () -> {
            var a = factory.get();
            var b = factory.get();
            a.set(KEY, PersistentDataType.INTEGER, 1);
            a.set(OTHER, PersistentDataType.BYTE_ARRAY, new byte[] {2});
            b.set(OTHER, PersistentDataType.BYTE_ARRAY, new byte[] {2});
            b.set(KEY, PersistentDataType.INTEGER, 1);
            check(a.equals(b), "equal maps independent of insertion order");
            check(a.hashCode() == b.hashCode(), "equal hash codes");
        });
        test("remove validates null key", () -> rejects(() -> factory.get().remove((NamespacedKey) null)));
    }

    static void run() {
        contracts(VPersistentData::new);
        if (failed != 0) throw new AssertionError(failed + " persistent data contracts failed");
    }

    /** Pass purpur for the official comparison; otherwise use the layer's implementation. */
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("purpur")) {
            Class<?> registry = Class.forName("org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry");
            var constructor = Class.forName("org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer")
                    .getConstructor(registry);
            Object types = registry.getConstructor().newInstance();
            contracts(() -> {
                try {
                    return (PersistentDataContainer) constructor.newInstance(types);
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            });
        } else {
            run();
        }
        System.out.println("Persistence contracts: " + passed + " passed, " + failed + " failed");
        if (failed != 0) throw new AssertionError("Persistent data contract failures");
    }
}
