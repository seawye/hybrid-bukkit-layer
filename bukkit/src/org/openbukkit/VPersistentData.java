// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.key.Key;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.ListPersistentDataType;
import org.bukkit.persistence.PersistentDataAdapterContext;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

/**
 * A {@link PersistentDataContainer}: values in their primitive form, keyed by namespaced key. As NBT
 * it is a compound (an item's {@code custom_data.PublicBukkitValues}), written with {@link Snbt}.
 */
public final class VPersistentData extends org.bukkit.craftbukkit.persistence.DirtyCraftPersistentDataContainer
        implements PersistentDataContainer, PersistentDataAdapterContext {
    private final Map<NamespacedKey, Object> values = new LinkedHashMap<>();

    public VPersistentData() {}

    /** A container read from its NBT compound. */
    @SuppressWarnings("unchecked")
    static VPersistentData fromNbt(Map<String, Object> nbt) {
        VPersistentData d = new VPersistentData();
        nbt.forEach((k, v) -> {
            NamespacedKey key = NamespacedKey.fromString(k);
            if (key != null) {
                d.values.put(key, fromNbtValue(v));
            }
        });
        return d;
    }

    /** Decode compounds at every depth, including compounds inside lists. */
    @SuppressWarnings("unchecked")
    private static Object fromNbtValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return fromNbt((Map<String, Object>) map);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            list.forEach(v -> out.add(fromNbtValue(v)));
            return out;
        }
        return copyValue(value);
    }

    /** Mutable API values are snapshots, not live references into the stored tags. */
    private static Object copyValue(Object value) {
        return switch (value) {
            case byte[] a -> a.clone();
            case int[] a -> a.clone();
            case long[] a -> a.clone();
            case VPersistentData d -> d.copy();
            case PersistentDataContainer d -> {
                VPersistentData copy = new VPersistentData();
                d.copyTo(copy, true);
                yield copy;
            }
            case PersistentDataContainer[] a -> {
                PersistentDataContainer[] out = new PersistentDataContainer[a.length];
                for (int i = 0; i < a.length; i++) out[i] = (PersistentDataContainer) copyValue(a[i]);
                yield out;
            }
            case List<?> list -> {
                List<Object> out = new ArrayList<>(list.size());
                list.forEach(v -> out.add(copyValue(v)));
                yield out;
            }
            default -> value;
        };
    }

    @Override
    protected String nbtText() {
        return Snbt.write(toNbt());
    }

    @Override
    protected void putNbtText(String snbt) {
        values.putAll(fromNbt(Snbt.compound(snbt)).values);
    }

    @Override
    protected void removeRaw(String key) {
        NamespacedKey k = NamespacedKey.fromString(key);
        if (k != null) {
            values.remove(k);
        }
    }

    @Override
    protected void clearRaw() {
        values.clear();
    }

    /** The NBT compound of this container. */
    Map<String, Object> toNbt() {
        Map<String, Object> out = new LinkedHashMap<>();
        values.forEach((k, v) -> out.put(k.toString(), nbt(v)));
        return out;
    }

    private static Object nbt(Object v) {
        if (v instanceof VPersistentData d) {
            return d.toNbt();
        }
        if (v instanceof PersistentDataContainer[] a) {
            List<Object> l = new ArrayList<>();
            for (PersistentDataContainer c : a) {
                l.add(((VPersistentData) c).toNbt());
            }
            return l;
        }
        if (v instanceof List<?> list) {
            List<Object> l = new ArrayList<>();
            list.forEach(x -> l.add(nbt(x)));
            return l;
        }
        if (v instanceof Boolean b) {
            return (byte) (b ? 1 : 0);
        }
        return v;
    }

    @Override
    public PersistentDataContainer newPersistentDataContainer() {
        return new VPersistentData();
    }

    @Override
    public <P, C> void set(NamespacedKey key, PersistentDataType<P, C> type, C value) {
        Object primitive = primitiveOf(key, type, value, this);
        // The deprecated container array and LIST.dataContainers() are the same NBT list.
        values.put(
                key,
                copyValue(primitive instanceof PersistentDataContainer[] a ? java.util.Arrays.asList(a) : primitive));
    }

    /** As Paper: the arguments checked (IllegalArgumentException), the value as its primitive type. */
    static <P, C> P primitiveOf(
            NamespacedKey key, PersistentDataType<P, C> type, C value, PersistentDataAdapterContext context) {
        check(key, type);
        VEntityKinds.notNull(value, "The provided value");
        P p = type.toPrimitive(value, context);
        if (!type.getPrimitiveType().isInstance(p)) {
            throw new IllegalArgumentException(
                    "The found tag instance (" + p.getClass().getSimpleName() + ") cannot store "
                            + type.getPrimitiveType().getSimpleName());
        }
        return p;
    }

    /** As Paper: a null key or type is an IllegalArgumentException. */
    static void check(NamespacedKey key, PersistentDataType<?, ?> type) {
        VEntityKinds.notNull(key, "The NamespacedKey key");
        VEntityKinds.notNull(type, "The provided type");
    }

    @Override
    public void remove(NamespacedKey key) {
        VEntityKinds.notNull(key, "The NamespacedKey key");
        values.remove(key);
    }

    @Override
    public void readFromBytes(byte[] bytes, boolean clear) throws IOException {
        if (clear) {
            values.clear();
        }
        values.putAll(fromNbt(parse(bytes)).values);
    }

    /** What {@link #serializeToBytes} wrote: binary NBT as Paper's, or SNBT as earlier versions of the layer wrote. */
    static Map<String, Object> parse(byte[] bytes) throws IOException {
        if (bytes.length > 0 && bytes[0] == '{') {
            try {
                return Snbt.compound(new String(bytes, StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                throw new IOException(e);
            }
        }
        return BinaryNbt.readRoot(bytes);
    }

    @Override
    public <P, C> boolean has(NamespacedKey key, PersistentDataType<P, C> type) {
        check(key, type);
        Object v = values.get(key);
        return v != null && matches(v, type);
    }

    @Override
    public boolean has(NamespacedKey key) {
        VEntityKinds.notNull(key, "The NamespacedKey key");
        return values.containsKey(key);
    }

    @Override
    public <P, C> C get(NamespacedKey key, PersistentDataType<P, C> type) {
        check(key, type);
        Object v = values.get(key);
        if (v == null) {
            return null;
        }
        P p = primitive(v, type);
        if (p == null) {
            throw new IllegalArgumentException("The value of " + key + " is not a "
                    + type.getPrimitiveType().getSimpleName());
        }
        return type.fromPrimitive(p, this);
    }

    /** Type probes need no detached copies of arrays, lists or nested containers. */
    private static boolean matches(Object value, PersistentDataType<?, ?> type) {
        if (type.getPrimitiveType() == List.class) {
            return type instanceof ListPersistentDataType<?, ?> listType
                    && value instanceof List<?> list
                    && list.stream().allMatch(v -> matches(v, listType.elementType()));
        }
        return primitive(value, type.getPrimitiveType()) != null;
    }

    /** A typed list must also match its element's NBT type; an empty list matches every element type. */
    @SuppressWarnings("unchecked")
    private static <P> P primitive(Object value, PersistentDataType<P, ?> type) {
        if (type.getPrimitiveType() == List.class) {
            if (!(type instanceof ListPersistentDataType<?, ?> listType) || !(value instanceof List<?> list)) {
                return null;
            }
            List<Object> out = new ArrayList<>(list.size());
            for (Object entry : list) {
                Object primitive = primitive(entry, listType.elementType());
                if (primitive == null) return null;
                out.add(primitive);
            }
            return (P) out;
        }
        P primitive = primitive(value, type.getPrimitiveType());
        return primitive == null ? null : (P) copyValue(primitive);
    }

    /** A stored value as its exact NBT primitive type; never narrow or widen numeric tags. */
    @SuppressWarnings("unchecked")
    private static <P> P primitive(Object v, Class<P> type) {
        if (type.isInstance(v)) {
            return (P) v;
        }
        // Earlier layer SNBT could contain true/false; its NBT representation is a byte.
        if (v instanceof Boolean b && type == Byte.class) {
            return (P) (Byte) (byte) (b ? 1 : 0);
        }
        if (v instanceof List<?> l && type == PersistentDataContainer[].class) {
            PersistentDataContainer[] a = new PersistentDataContainer[l.size()];
            for (int i = 0; i < a.length; i++) {
                if (!(l.get(i) instanceof PersistentDataContainer c)) {
                    return null;
                }
                a[i] = c;
            }
            return (P) a;
        }
        return null;
    }

    @Override
    public <P, C> C getOrDefault(NamespacedKey key, PersistentDataType<P, C> type, C defaultValue) {
        if (key == null || type == null) {
            throw new IllegalArgumentException("The " + (key == null ? "key" : "type") + " cannot be null");
        }
        C v = get(key, type);
        return v != null ? v : defaultValue;
    }

    @Override
    public PersistentDataType<?, ?> getPrimitiveStorageType(Key key) {
        if (key == null) {
            throw new IllegalArgumentException("The key cannot be null");
        }
        Object v = values.get(key instanceof NamespacedKey k ? k : new NamespacedKey(key.namespace(), key.value()));
        return switch (v) {
            case null -> null;
            case Byte b -> PersistentDataType.BYTE;
            case Short b -> PersistentDataType.SHORT;
            case Integer b -> PersistentDataType.INTEGER;
            case Long b -> PersistentDataType.LONG;
            case Float b -> PersistentDataType.FLOAT;
            case Double b -> PersistentDataType.DOUBLE;
            case Boolean b -> PersistentDataType.BOOLEAN;
            case String b -> PersistentDataType.STRING;
            case byte[] b -> PersistentDataType.BYTE_ARRAY;
            case int[] b -> PersistentDataType.INTEGER_ARRAY;
            case long[] b -> PersistentDataType.LONG_ARRAY;
            case PersistentDataContainer b -> PersistentDataType.TAG_CONTAINER;
            default -> null;
        };
    }

    @Override
    public Set<NamespacedKey> getKeys() {
        return Set.copyOf(values.keySet());
    }

    @Override
    public boolean isEmpty() {
        return values.isEmpty();
    }

    @Override
    public void copyTo(PersistentDataContainer other, boolean replace) {
        VEntityKinds.notNull(other, "The target container");
        if (!(other instanceof VPersistentData o)) {
            // a stored container (a block's, an entity's, an item's): its values as one write
            Map<String, Object> nbt = toNbt();
            if (!replace) nbt.keySet().removeIf(k -> other.has(NamespacedKey.fromString(k)));
            if (nbt.isEmpty()) return;
            try {
                other.readFromBytes(BinaryNbt.write(nbt), false);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return;
        }
        values.forEach((k, v) -> {
            if (replace || !o.values.containsKey(k)) {
                o.values.put(k, copyValue(v));
            }
        });
    }

    @Override
    public PersistentDataAdapterContext getAdapterContext() {
        // a context of its own, as Paper's (not the container itself)
        return this::newPersistentDataContainer;
    }

    @Override
    public byte[] serializeToBytes() {
        // as Paper: the compound as uncompressed binary NBT
        return BinaryNbt.write(toNbt());
    }

    @Override
    public int getSize() {
        return values.size();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof VPersistentData d && equalNbt(toNbt(), d.toNbt());
    }

    @Override
    public int hashCode() {
        return hashNbt(toNbt());
    }

    /** Compound order is not part of NBT equality; array contents and numeric tag types are. */
    private static boolean equalNbt(Object a, Object b) {
        if (a instanceof Map<?, ?> left && b instanceof Map<?, ?> right) {
            return left.keySet().equals(right.keySet())
                    && left.entrySet().stream().allMatch(e -> equalNbt(e.getValue(), right.get(e.getKey())));
        }
        if (a instanceof List<?> left && b instanceof List<?> right) {
            if (left.size() != right.size()) return false;
            for (int i = 0; i < left.size(); i++) {
                if (!equalNbt(left.get(i), right.get(i))) return false;
            }
            return true;
        }
        return java.util.Objects.deepEquals(a, b);
    }

    private static int hashNbt(Object value) {
        return switch (value) {
            case Map<?, ?> map ->
                map.entrySet().stream()
                        .mapToInt(e -> e.getKey().hashCode() ^ hashNbt(e.getValue()))
                        .sum();
            case List<?> list -> {
                int hash = 1;
                for (Object entry : list) hash = 31 * hash + hashNbt(entry);
                yield hash;
            }
            case byte[] a -> java.util.Arrays.hashCode(a);
            case int[] a -> java.util.Arrays.hashCode(a);
            case long[] a -> java.util.Arrays.hashCode(a);
            default -> value.hashCode();
        };
    }

    VPersistentData copy() {
        VPersistentData d = new VPersistentData();
        values.forEach((k, v) -> d.values.put(k, copyValue(v)));
        return d;
    }
}
