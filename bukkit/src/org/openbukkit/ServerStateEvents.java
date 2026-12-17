// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.openbukkit.Events.uuid;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.destroystokyo.paper.event.server.ServerTickStartEvent;
import io.papermc.paper.event.player.PlayerItemFrameChangeEvent;
import io.papermc.paper.event.server.ServerResourcesReloadedEvent;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerHarvestBlockEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridEvents;
import org.openbukkit.jvm.Native;

/**
 * The native events of hybrid.events 1.30 → Bukkit events: the tick's start and end, reloaded
 * data packs, the entities of a chunk loading and unloading, book edits, harvests of berry bushes
 * and cave vines, and item frame changes. Servers without them keep the layer's own emulation
 * ({@link ServerTicks}, {@link WorldStateEvents}); the others were not delivered there.
 */
final class ServerStateEvents {
    private ServerStateEvents() {}

    /**
     * Whether the server fires the events of hybrid.events 1.30. The JVM option {@code
     * -Dopenbukkit.server-events=layer} keeps the layer's own paths (ping packets, tick
     * emulation, cookie packets) to compare both.
     */
    static final boolean NATIVE = !"layer".equals(System.getProperty("openbukkit.server-events"))
            && !Native.table(HybridEvents.NAME, HybridEvents.MAJOR, 30).equals(MemorySegment.NULL);

    static void kinds(Map<Class<? extends Event>, Integer> m) {
        if (!NATIVE) {
            return;
        }
        m.put(ServerTickStartEvent.class, HybridEvents.event.TICK_START);
        m.put(ServerTickEndEvent.class, HybridEvents.event.TICK_END);
        m.put(ServerResourcesReloadedEvent.class, HybridEvents.event.RESOURCES_RELOADED);
        m.put(EntitiesLoadEvent.class, HybridEvents.event.ENTITIES_LOAD);
        m.put(EntitiesUnloadEvent.class, HybridEvents.event.ENTITIES_UNLOAD);
        m.put(PlayerEditBookEvent.class, HybridEvents.event.PLAYER_EDIT_BOOK);
        m.put(PlayerHarvestBlockEvent.class, HybridEvents.event.PLAYER_HARVEST_BLOCK);
        m.put(PlayerItemFrameChangeEvent.class, HybridEvents.event.PLAYER_ITEM_FRAME_CHANGE);
    }

    static Events.State create(int kind, MemorySegment h) {
        if (!NATIVE) {
            return null;
        }
        return switch (kind) {
            case HybridEvents.event.TICK_START, HybridEvents.event.TICK_END ->
                tick(kind == HybridEvents.event.TICK_END, h.reinterpret(HybridEvents.TickEvent.SIZE));
            case HybridEvents.event.RESOURCES_RELOADED -> reloaded(h.reinterpret(HybridEvents.ReloadEvent.SIZE));
            case HybridEvents.event.ENTITIES_LOAD, HybridEvents.event.ENTITIES_UNLOAD ->
                entities(kind == HybridEvents.event.ENTITIES_UNLOAD, h.reinterpret(HybridEvents.ChunkEntitiesEvent.SIZE));
            case HybridEvents.event.PLAYER_EDIT_BOOK -> editBook(h.reinterpret(HybridEvents.EditBookEvent.SIZE));
            case HybridEvents.event.PLAYER_HARVEST_BLOCK -> harvest(h.reinterpret(HybridEvents.HarvestBlockEvent.SIZE));
            case HybridEvents.event.PLAYER_ITEM_FRAME_CHANGE ->
                itemFrame(h.reinterpret(HybridEvents.ItemFrameChangeEvent.SIZE));
            default -> null;
        };
    }

    private static Events.State tick(boolean end, MemorySegment e) {
        int tick = (int) e.get(JAVA_LONG, HybridEvents.TickEvent.tick);
        if (!end) {
            return Events.listens(ServerTickStartEvent.class)
                    ? EventStates.Fire.of(e, new ServerTickStartEvent(tick), null)
                    : null;
        }
        if (!Events.listens(ServerTickEndEvent.class)) {
            return null;
        }
        double millis = e.get(JAVA_LONG, HybridEvents.TickEvent.duration) / 1e6;
        long remaining = e.get(JAVA_LONG, HybridEvents.TickEvent.remaining);
        return EventStates.Fire.of(e, new ServerTickEndEvent(tick, millis, remaining), null);
    }

    private static Events.State reloaded(MemorySegment e) {
        if (!Events.listens(ServerResourcesReloadedEvent.class)) {
            return null;
        }
        var cause = e.get(JAVA_INT, HybridEvents.ReloadEvent.cause) == HybridEvents.reload_cause.PLUGIN
                ? ServerResourcesReloadedEvent.Cause.PLUGIN
                : ServerResourcesReloadedEvent.Cause.COMMAND;
        return EventStates.Fire.of(e, new ServerResourcesReloadedEvent(cause), null);
    }

    private static Events.State entities(boolean unload, MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.ChunkEntitiesEvent.world);
        if (w == null || !Events.listens(unload ? EntitiesUnloadEvent.class : EntitiesLoadEvent.class)) {
            return null;
        }
        var chunk = VChunk.create(
                w, e.get(JAVA_INT, HybridEvents.ChunkEntitiesEvent.x), e.get(JAVA_INT, HybridEvents.ChunkEntitiesEvent.z));
        long n = e.get(JAVA_LONG, HybridEvents.ChunkEntitiesEvent.entities + HybridCore.Items.len);
        MemorySegment ids = n == 0
                ? MemorySegment.NULL
                : e.get(ADDRESS, HybridEvents.ChunkEntitiesEvent.entities + HybridCore.Items.ptr)
                        .reinterpret(n * HybridCore.Uuid.SIZE);
        List<Entity> list = new ArrayList<>((int) n);
        for (long i = 0; i < n; i++) {
            UUID id = Native.uuid(ids.asSlice(i * HybridCore.Uuid.SIZE, HybridCore.Uuid.SIZE));
            Entity entity = WorldEvents.entity(w, id, null);
            if (entity != null) {
                list.add(entity);
            }
        }
        Event event = unload ? new EntitiesUnloadEvent(chunk, list) : new EntitiesLoadEvent(chunk, list);
        return EventStates.Fire.of(e, event, null);
    }

    private static Events.State editBook(MemorySegment e) {
        Player player = Layer.server.players.get(uuid(e, HybridEvents.EditBookEvent.player));
        if (player == null || !Events.listens(PlayerEditBookEvent.class)) {
            return null;
        }
        ItemStack previous = WorldEvents.stack(e, HybridEvents.EditBookEvent.previous);
        ItemStack book = WorldEvents.stack(e, HybridEvents.EditBookEvent.book);
        if (!(previous.getItemMeta() instanceof BookMeta before) || !(book.getItemMeta() instanceof BookMeta after)) {
            return null;
        }
        boolean signing = e.get(JAVA_INT, HybridEvents.EditBookEvent.signing) != 0;
        int slot = e.get(JAVA_INT, HybridEvents.EditBookEvent.slot);
        var event = new PlayerEditBookEvent(player, slot == 40 ? -1 : slot, before, after, signing);
        BookMeta sent = after.clone();
        return EventStates.Fire.of(e, event, () -> {
            e.set(JAVA_INT, HybridEvents.EditBookEvent.signing, event.isSigning() ? 1 : 0);
            if (event.getNewBookMeta().equals(sent) && event.isSigning() == signing) {
                return;
            }
            // The book the server keeps: the plugin's pages and title, as written or writable book.
            ItemStack out = new ItemStack(event.isSigning() ? Material.WRITTEN_BOOK : Material.WRITABLE_BOOK);
            out.setItemMeta(event.getNewBookMeta());
            WorldEvents.setStacks(e.get(ADDRESS, HybridEvents.EditBookEvent.book_out), List.of(out));
        });
    }

    private static Events.State harvest(MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.HarvestBlockEvent.world);
        Player player = Layer.server.players.get(uuid(e, HybridEvents.HarvestBlockEvent.player));
        if (w == null || player == null || !Events.listens(PlayerHarvestBlockEvent.class)) {
            return null;
        }
        List<ItemStack> drops = WorldEvents.stacks(e, HybridEvents.HarvestBlockEvent.drops);
        List<ItemStack> before = BlockSystemEvents.copy(drops);
        Block block = WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.HarvestBlockEvent.pos));
        EquipmentSlot hand =
                e.get(JAVA_INT, HybridEvents.HarvestBlockEvent.hand) == 0 ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        var event = new PlayerHarvestBlockEvent(player, block, hand, drops);
        return EventStates.Fire.of(e, event, () -> {
            if (!event.getItemsHarvested().equals(before)) {
                WorldEvents.setStacks(
                        e.get(ADDRESS, HybridEvents.HarvestBlockEvent.drops_out), event.getItemsHarvested());
            }
        });
    }

    private static Events.State itemFrame(MemorySegment e) {
        Player player = Layer.server.players.get(uuid(e, HybridEvents.ItemFrameChangeEvent.player));
        if (player == null || !Events.listens(PlayerItemFrameChangeEvent.class)) {
            return null;
        }
        if (!(WorldEvents.entity((VWorld) player.getWorld(), uuid(e, HybridEvents.ItemFrameChangeEvent.frame), null)
                instanceof ItemFrame frame)) {
            return null;
        }
        var action = switch (e.get(JAVA_INT, HybridEvents.ItemFrameChangeEvent.action)) {
            case HybridEvents.item_frame_action.PLACE -> PlayerItemFrameChangeEvent.ItemFrameChangeAction.PLACE;
            case HybridEvents.item_frame_action.REMOVE -> PlayerItemFrameChangeEvent.ItemFrameChangeAction.REMOVE;
            default -> PlayerItemFrameChangeEvent.ItemFrameChangeAction.ROTATE;
        };
        ItemStack item = WorldEvents.stack(e, HybridEvents.ItemFrameChangeEvent.item);
        ItemStack before = item.clone();
        var event = new PlayerItemFrameChangeEvent(player, frame, item, action);
        return EventStates.Fire.of(e, event, () -> {
            if (!event.getItemStack().equals(before)) {
                WorldEvents.setStacks(
                        e.get(ADDRESS, HybridEvents.ItemFrameChangeEvent.item_out), List.of(event.getItemStack()));
            }
        });
    }
}
