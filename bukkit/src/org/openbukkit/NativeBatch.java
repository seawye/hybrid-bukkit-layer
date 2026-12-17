// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;
import org.openbukkit.abi.HybridBlocks;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridInventories;
import org.openbukkit.abi.HybridPlayers;
import org.openbukkit.abi.HybridWorlds;
import org.openbukkit.jvm.Native;

/**
 * The host calls that read or write many values at once: the slots and offers of any holder
 * (inventories 1.6), a chunk's height map and block entity data as binary NBT (blocks 1.10),
 * particles and sounds for a world's players (worlds 1.17) and the players the server knows
 * (players 1.15). Each answers null, false or a failed status when the server lacks the call or
 * refuses it, so that the caller takes its older path.
 */
final class NativeBatch {
    private NativeBatch() {}

    /** Which of the interface versions the server has (asked once). */
    private static final class Has {
        static final boolean HOLDERS = on(HybridInventories.NAME, HybridInventories.MAJOR, 6);
        static final boolean BLOCKS = on(HybridBlocks.NAME, HybridBlocks.MAJOR, 10);
        static final boolean WORLDS = on(HybridWorlds.NAME, HybridWorlds.MAJOR, 17);
        static final boolean PLAYERS = on(HybridPlayers.NAME, HybridPlayers.MAJOR, 15);

        private static boolean on(String name, int major, int minor) {
            return !Native.table(name, major, minor).equals(MemorySegment.NULL);
        }
    }

    /** The status of a call the server does not have. */
    static final int MISSING = HybridCore.status.UNSUPPORTED;

    // ----- Holders

    /** Which slots a holder record names. */
    record Holder(int kind, UUID entity, World world, int x, int y, int z) {
        /** The slots of the block entity at a position alone (one half of a double chest). */
        static Holder blockEntity(World world, int x, int y, int z) {
            return new Holder(HybridInventories.holder.BLOCK_ENTITY, null, world, x, y, z);
        }

        /** An entity's slots or offers (a player's inventory, a minecart's items, a villager's offers). */
        static Holder entity(UUID entity) {
            return new Holder(HybridInventories.holder.ENTITY, entity, null, 0, 0, 0);
        }

        /** The menu a player has open. */
        static Holder menu(UUID player) {
            return new Holder(HybridInventories.holder.MENU, player, null, 0, 0, 0);
        }

        MemorySegment record(Native.Scratch s) {
            MemorySegment rec = s.alloc(HybridInventories.Holder.SIZE);
            rec.fill((byte) 0);
            rec.set(JAVA_INT, HybridInventories.Holder.size, (int) HybridInventories.Holder.SIZE);
            rec.set(JAVA_INT, HybridInventories.Holder.kind, kind);
            if (entity != null) {
                rec.asSlice(HybridInventories.Holder.entity, HybridCore.Uuid.SIZE).copyFrom(s.uuid(entity));
            }
            if (world != null) {
                rec.asSlice(HybridInventories.Holder.pos, HybridCore.BlockPos.SIZE).copyFrom(s.pos(x, y, z));
                rec.asSlice(HybridInventories.Holder.world, HybridCore.WorldHandle.SIZE)
                        .copyFrom(s.world(Api.handle(((VWorld) world).id)));
            }
            return rec;
        }
    }

    /** The SNBT of slots {@code 0..count} of a holder ({@code ""} for an empty slot); null when the server refused. */
    static String[] slots(Holder holder, int count) {
        return slots(holder, 0, count);
    }

    static String[] slots(Holder holder, int first, int count) {
        if (!Has.HOLDERS) {
            return null;
        }
        var s = Native.scratch();
        MemorySegment data = s.alloc(8L * Math.max(count, 1));
        data.fill((byte) 0);
        int status = HybridInventories.slots(Ctx.current(), holder.record(s), first, s.items(data, count));
        if (status != HybridCore.status.OK) {
            return null;
        }
        // The scratch memory is reused by the next call: the handles first.
        long[] handles = data.asSlice(0, 8L * count).toArray(JAVA_LONG);
        String[] out = new String[count];
        for (int i = 0; i < count; i++) {
            out[i] = Api.take(handles[i]);
        }
        return out;
    }

    /**
     * Writes slots {@code first..} of a holder as hoppers do (the block's comparator output and
     * its saving follow); the server's status, {@link #MISSING} without the call.
     */
    static int setSlots(Holder holder, int first, ItemStack[] stacks) {
        if (!Has.HOLDERS) {
            return MISSING;
        }
        long[] handles = new long[stacks.length];
        try {
            for (int i = 0; i < stacks.length; i++) {
                handles[i] = handle(stacks[i]);
            }
            var s = Native.scratch();
            MemorySegment data = s.alloc(8L * Math.max(handles.length, 1));
            MemorySegment.copy(handles, 0, data, JAVA_LONG, 0, handles.length);
            return HybridInventories.set_slots(Ctx.current(), holder.record(s), first, s.items(data, handles.length));
        } finally {
            for (long h : handles) {
                Api.release(h);
            }
        }
    }

    /** A new stack handle of a Bukkit stack (the empty stack for null or air). */
    private static long handle(ItemStack item) {
        return item == null || item.isEmpty() ? HybridCore.item_stack.EMPTY : Api.stack(VItemStack.snbt(item));
    }

    /** An offer as the host pushes it: the stack handles are the layer's until it releases them. */
    private record Offer(
            long buy,
            long buyB,
            long sell,
            int uses,
            int maxUses,
            int xp,
            float priceMultiplier,
            int demand,
            int specialPrice,
            boolean rewardExp) {}

    static boolean hasOffers() {
        return Has.HOLDERS;
    }

    private static List<Offer> offerRecords(Holder holder) {
        if (!Has.HOLDERS) {
            return null;
        }
        List<Offer> out = new ArrayList<>();
        // The holder before the list sink, which comes after it in the scratch memory.
        MemorySegment rec = holder.record(Native.scratch());
        int status = Native.forEach(
                sink -> HybridInventories.offers(Ctx.current(), rec, sink),
                o -> out.add(new Offer(
                        o.get(JAVA_LONG, HybridInventories.MerchantOffer.buy),
                        o.get(JAVA_LONG, HybridInventories.MerchantOffer.buy_b),
                        o.get(JAVA_LONG, HybridInventories.MerchantOffer.sell),
                        o.get(JAVA_INT, HybridInventories.MerchantOffer.uses),
                        o.get(JAVA_INT, HybridInventories.MerchantOffer.max_uses),
                        o.get(JAVA_INT, HybridInventories.MerchantOffer.xp),
                        o.get(JAVA_FLOAT, HybridInventories.MerchantOffer.price_multiplier),
                        o.get(JAVA_INT, HybridInventories.MerchantOffer.demand),
                        o.get(JAVA_INT, HybridInventories.MerchantOffer.special_price),
                        o.get(JAVA_INT, HybridInventories.MerchantOffer.reward_exp) != 0)));
        if (status != HybridCore.status.OK) {
            out.forEach(NativeBatch::release);
            Ctx.check(status, "Merchant.getRecipes");
        }
        return out;
    }

    private static void release(Offer o) {
        Api.release(o.buy);
        Api.release(o.buyB);
        Api.release(o.sell);
    }

    /** The offers of a merchant (a villager, a wandering trader, an open merchant menu); null on older servers. */
    static List<MerchantRecipe> offers(Holder holder) {
        List<Offer> records = offerRecords(holder);
        if (records == null) {
            return null;
        }
        List<MerchantRecipe> out = new ArrayList<>(records.size());
        try {
            for (Offer o : records) {
                MerchantRecipe r = new MerchantRecipe(
                        VItemStack.fromSnbt(offerStack(o.sell)),
                        o.uses,
                        o.maxUses,
                        o.rewardExp,
                        o.xp,
                        o.priceMultiplier,
                        o.demand,
                        o.specialPrice);
                List<ItemStack> ingredients = new ArrayList<>(2);
                ingredients.add(VItemStack.fromSnbt(offerStack(o.buy)));
                String second = offerStack(o.buyB);
                if (!second.isEmpty()) {
                    ingredients.add(VItemStack.fromSnbt(second));
                }
                r.setIngredients(ingredients);
                out.add(r);
            }
            return out;
        } finally {
            records.forEach(NativeBatch::release);
        }
    }

    private static String offerStack(long handle) {
        String text = Api.snbt(handle);
        if (handle != HybridCore.item_stack.EMPTY && text.isEmpty())
            throw new IllegalStateException("Unreadable merchant item");
        return text;
    }

    /** The uses of each offer of a merchant; null on older servers. */
    static int[] offerUses(Holder holder) {
        List<Offer> records = offerRecords(holder);
        if (records == null) {
            return null;
        }
        int[] out = new int[records.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = records.get(i).uses;
            release(records.get(i));
        }
        return out;
    }

    /**
     * Replaces a merchant's offers (a trading player's menu shows the new ones at once, its
     * result slot empties); the server's status, {@link #MISSING} without the call.
     */
    static int setOffers(Holder holder, List<MerchantRecipe> recipes) {
        if (!Has.HOLDERS) {
            return MISSING;
        }
        long[] handles = new long[recipes.size() * 3];
        try {
            int[][] values = new int[recipes.size()][];
            for (int i = 0; i < recipes.size(); i++) {
                MerchantRecipe r = recipes.get(i);
                List<ItemStack> ingredients = r.getIngredients();
                if (ingredients.isEmpty()
                        || ingredients.getFirst() == null
                        || ingredients.getFirst().isEmpty()) {
                    throw new IllegalArgumentException("A merchant recipe needs an ingredient");
                }
                handles[3 * i] = Api.inventoryStack(VItemStack.snbt(ingredients.getFirst()));
                handles[3 * i + 1] = ingredients.size() > 1
                        ? Api.inventoryStack(VItemStack.snbt(ingredients.get(1)))
                        : HybridCore.item_stack.EMPTY;
                handles[3 * i + 2] = Api.inventoryStack(VItemStack.snbt(r.getResult()));
                values[i] = new int[] {
                    r.getUses(), r.getMaxUses(), r.getVillagerExperience(), r.getDemand(), r.getSpecialPrice()
                };
            }
            var s = Native.scratch();
            long size = HybridInventories.MerchantOffer.SIZE;
            MemorySegment data = s.alloc(size * Math.max(recipes.size(), 1));
            data.fill((byte) 0);
            for (int i = 0; i < recipes.size(); i++) {
                MemorySegment o = data.asSlice(size * i, size);
                o.set(JAVA_INT, HybridInventories.MerchantOffer.size, (int) size);
                o.set(JAVA_LONG, HybridInventories.MerchantOffer.buy, handles[3 * i]);
                o.set(JAVA_LONG, HybridInventories.MerchantOffer.buy_b, handles[3 * i + 1]);
                o.set(JAVA_LONG, HybridInventories.MerchantOffer.sell, handles[3 * i + 2]);
                o.set(JAVA_INT, HybridInventories.MerchantOffer.uses, values[i][0]);
                o.set(JAVA_INT, HybridInventories.MerchantOffer.max_uses, values[i][1]);
                o.set(JAVA_INT, HybridInventories.MerchantOffer.xp, values[i][2]);
                o.set(
                        JAVA_FLOAT,
                        HybridInventories.MerchantOffer.price_multiplier,
                        recipes.get(i).getPriceMultiplier());
                o.set(JAVA_INT, HybridInventories.MerchantOffer.demand, values[i][3]);
                o.set(JAVA_INT, HybridInventories.MerchantOffer.special_price, values[i][4]);
                o.set(
                        JAVA_INT,
                        HybridInventories.MerchantOffer.reward_exp,
                        recipes.get(i).hasExperienceReward() ? 1 : 0);
            }
            return HybridInventories.set_offers(Ctx.current(), holder.record(s), s.items(data, recipes.size()));
        } finally {
            for (long h : handles) {
                Api.release(h);
            }
        }
    }

    // ----- Blocks

    /** Which height map {@code heights} reads. */
    static final int MOTION_BLOCKING = HybridBlocks.heightmap.MOTION_BLOCKING;

    /**
     * The height map {@code map} of the chunk holding column x/z at that column: the Y above its
     * highest block, loading the chunk as block reads do; {@link Integer#MIN_VALUE} when the
     * server has no such call.
     */
    static int height(World world, int x, int z, int map) {
        if (!Has.BLOCKS) {
            return Integer.MIN_VALUE;
        }
        int[] out = new int[1];
        int status = heights(world, x, z, map, out);
        if (status == HybridCore.status.NOT_LOADED && NativeAccess.loadChunk(((VWorld) world).id, x >> 4, z >> 4)) {
            status = heights(world, x, z, map, out);
        }
        Ctx.check(status, "Block height");
        return out[0];
    }

    private static int heights(World world, int x, int z, int map, int[] out) {
        var s = Native.scratch();
        MemorySegment data = s.alloc(4 * 256);
        int status = HybridBlocks.heights(
                Ctx.current(), s.world(Api.handle(((VWorld) world).id)), x >> 4, z >> 4, map, s.items(data, 256));
        out[0] = data.getAtIndex(JAVA_INT, (x & 15) + (z & 15) * 16);
        return status;
    }

    /** The block entity's data at a position from binary NBT; null when the server has no such call. */
    static Map<String, Object> blockEntity(World world, int x, int y, int z) {
        if (!Has.BLOCKS) {
            return null;
        }
        var s = Native.scratch();
        MemorySegment sink = Native.sink(s);
        int status = HybridBlocks.entity_nbt_bytes(
                Ctx.current(), s.world(Api.handle(((VWorld) world).id)), s.pos(x, y, z), sink);
        Ctx.check(status, "Block entity NBT");
        return BinaryNbt.read(Native.sunkBytes());
    }

    /**
     * Merges data into the block entity at a position as binary NBT; the server's status,
     * {@link #MISSING} without the call or for a value binary NBT has no form for.
     */
    static int mergeBlockEntity(World world, int x, int y, int z, Map<String, Object> data) {
        if (!Has.BLOCKS) {
            return MISSING;
        }
        byte[] bytes;
        try {
            bytes = BinaryNbt.write(data);
        } catch (IllegalArgumentException e) {
            return MISSING;
        }
        var s = Native.scratch();
        MemorySegment raw = s.alloc(Math.max(1, bytes.length));
        MemorySegment.copy(bytes, 0, raw, JAVA_BYTE, 0, bytes.length);
        MemorySegment rec = s.alloc(HybridCore.Bytes.SIZE);
        rec.set(ADDRESS, HybridCore.Bytes.ptr, raw);
        rec.set(JAVA_LONG, HybridCore.Bytes.len, bytes.length);
        return HybridBlocks.merge_entity_nbt_bytes(
                Ctx.current(), s.world(Api.handle(((VWorld) world).id)), s.pos(x, y, z), rec);
    }

    static boolean breakBlock(VWorld world, int x, int y, int z, UUID player) {
        if (HybridBlocks.hostMinor() < 12 || Layer.server.world(world.id) != world) return false;
        long handle = world.handle;
        var s = Native.scratch();
        MemorySegment spec = s.alloc(HybridBlocks.BlockActionSpec.SIZE).fill((byte) 0);
        spec.set(JAVA_INT, HybridBlocks.BlockActionSpec.size, (int) HybridBlocks.BlockActionSpec.SIZE);
        spec.set(JAVA_INT, HybridBlocks.BlockActionSpec.action, HybridBlocks.block_action.BREAK_AS_PLAYER);
        MemorySegment.copy(s.uuid(player), 0, spec, HybridBlocks.BlockActionSpec.target, HybridCore.Uuid.SIZE);
        MemorySegment out = s.alloc(HybridCore.Value.SIZE);
        int status = HybridBlocks.act(Ctx.current(), s.world(handle), s.pos(x, y, z), spec, out);
        return status == HybridCore.status.OK && out.get(JAVA_LONG, HybridCore.Value.i) != 0;
    }

    static boolean updateState(
            VBlockState block,
            boolean force,
            boolean physics,
            VirtualStorage.Block bound,
            Map<String, Object> fields,
            java.util.Set<String> remove) {
        if (!Ctx.mine() || Layer.server.world(block.world.id) != block.world) return false;
        long handle = block.world.handle;
        if (bound != null && bound.world() != handle) return false;
        var s = Native.scratch();
        MemorySegment spec = s.alloc(HybridBlocks.BlockUpdate.SIZE).fill((byte) 0);
        spec.set(JAVA_INT, HybridBlocks.BlockUpdate.size, (int) HybridBlocks.BlockUpdate.SIZE);
        spec.set(JAVA_INT, HybridBlocks.BlockUpdate.state, block.state);
        spec.set(
                JAVA_INT,
                HybridBlocks.BlockUpdate.mode,
                physics ? HybridBlocks.set_mode.UPDATE : HybridBlocks.set_mode.NO_PHYSICS);
        spec.set(JAVA_INT, HybridBlocks.BlockUpdate.force, force ? 1 : 0);
        if (bound != null) spec.set(JAVA_INT, HybridBlocks.BlockUpdate.identity, bound.identity());
        if (!fields.isEmpty()) {
            byte[] bytes;
            try {
                bytes = BinaryNbt.write(fields);
            } catch (IllegalArgumentException ex) {
                return false;
            }
            MemorySegment raw = s.alloc(bytes.length);
            MemorySegment.copy(bytes, 0, raw, JAVA_BYTE, 0, bytes.length);
            spec.set(ADDRESS, HybridBlocks.BlockUpdate.nbt + HybridCore.Bytes.ptr, raw);
            spec.set(JAVA_LONG, HybridBlocks.BlockUpdate.nbt + HybridCore.Bytes.len, bytes.length);
        }
        if (!remove.isEmpty()) {
            MemorySegment keys = s.alloc(HybridCore.Str.SIZE * remove.size());
            long at = 0;
            for (String key : remove) {
                MemorySegment.copy(s.str(key), 0, keys, at, HybridCore.Str.SIZE);
                at += HybridCore.Str.SIZE;
            }
            MemorySegment.copy(
                    s.items(keys, remove.size()), 0, spec, HybridBlocks.BlockUpdate.remove, HybridCore.Items.SIZE);
        }
        MemorySegment out = s.alloc(JAVA_INT.byteSize());
        int status =
                HybridBlocks.update_state(Ctx.current(), s.world(handle), s.pos(block.x, block.y, block.z), spec, out);
        return status == HybridCore.status.OK && out.get(JAVA_INT, 0) != 0;
    }

    // ----- Worlds

    private static MemorySegment broadcast(Native.Scratch s) {
        MemorySegment to = s.alloc(HybridWorlds.Broadcast.SIZE);
        to.fill((byte) 0);
        to.set(JAVA_INT, HybridWorlds.Broadcast.size, (int) HybridWorlds.Broadcast.SIZE);
        // range 0: Vanilla's; except nil: nobody left out
        to.set(JAVA_DOUBLE, HybridWorlds.Broadcast.range, 0);
        return to;
    }

    /** Shows particles ({@code HybridPlayers.ParticleSpec}) to a world's players in Vanilla's range; false without the call. */
    static boolean particles(World world, MemorySegment spec) {
        if (!Has.WORLDS) {
            return false;
        }
        // after the spec in the scratch memory
        var s = Native.scratchKept();
        return HybridWorlds.particles(Native.plugin, s.world(Api.handle(((VWorld) world).id)), spec, broadcast(s))
                == HybridCore.status.OK;
    }

    /** Plays a sound ({@code HybridPlayers.SoundSpec}) to a world's players in Vanilla's range; false without the call. */
    static boolean sound(World world, MemorySegment spec) {
        if (!Has.WORLDS) {
            return false;
        }
        var s = Native.scratchKept();
        return HybridWorlds.play_sound(Native.plugin, s.world(Api.handle(((VWorld) world).id)), spec, broadcast(s))
                == HybridCore.status.OK;
    }

    // ----- Players

    /** Every player the server knows (who played here), with the last known name or null. */
    static Map<UUID, String> known() {
        if (!Has.PLAYERS) {
            throw new UnsupportedOperationException("Player directory unavailable");
        }
        Map<UUID, String> out = new LinkedHashMap<>();
        int status = Native.forEach(sink -> HybridPlayers.known(Native.plugin, sink), p -> {
            String name = Native.string(p.asSlice(HybridPlayers.KnownPlayer.name, HybridCore.Str.SIZE));
            out.put(
                    Native.uuid(p.asSlice(HybridPlayers.KnownPlayer.player, HybridCore.Uuid.SIZE)),
                    name.isEmpty() ? null : name);
        });
        Ctx.check(status, "list known players");
        return out;
    }
}
