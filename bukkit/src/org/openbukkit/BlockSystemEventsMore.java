// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.openbukkit.Events.uuid;
import static org.openbukkit.WorldEvents.block;
import static org.openbukkit.WorldEvents.pos;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import io.papermc.paper.event.block.BlockBreakBlockEvent;
import io.papermc.paper.event.block.BlockBreakProgressUpdateEvent;
import io.papermc.paper.event.block.BlockPreDispenseEvent;
import io.papermc.paper.event.block.CompostItemEvent;
import io.papermc.paper.event.block.PlayerShearBlockEvent;
import io.papermc.paper.event.block.TargetHitEvent;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.openbukkit.abi.HybridEvents;

/** The rest of {@link BlockSystemEvents}: blocks broken by blocks, digging progress, dispensers, shears, targets, composters. */
final class BlockSystemEventsMore {
    private BlockSystemEventsMore() {}

    static Events.State create(int kind, MemorySegment h) {
        return switch (kind) {
            case HybridEvents.event.BLOCK_BREAK_BLOCK -> breakBlock(h.reinterpret(HybridEvents.BlockBreakBlockEvent.SIZE));
            case HybridEvents.event.BLOCK_BREAK_PROGRESS -> progress(h.reinterpret(HybridEvents.BreakProgressEvent.SIZE));
            case HybridEvents.event.BLOCK_PRE_DISPENSE -> preDispense(h.reinterpret(HybridEvents.PreDispenseEvent.SIZE));
            case HybridEvents.event.PLAYER_SHEAR_BLOCK -> shear(h.reinterpret(HybridEvents.ShearBlockEvent.SIZE));
            case HybridEvents.event.TARGET_HIT -> target(h.reinterpret(HybridEvents.TargetHitEvent.SIZE));
            case HybridEvents.event.BLOCK_DESTROY -> destroy(h.reinterpret(HybridEvents.BlockDestroyEvent.SIZE));
            case HybridEvents.event.COMPOST_ITEM -> compost(h.reinterpret(HybridEvents.CompostEvent.SIZE));
            default -> WorldSystemEvents.create(kind, h);
        };
    }

    private static Events.State breakBlock(MemorySegment e) {
        VWorld w = BlockSystemEvents.w(e, HybridEvents.BlockBreakBlockEvent.world);
        if (w == null || !Events.listens(BlockBreakBlockEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.BlockBreakBlockEvent.pos));
        Block source = block(w, pos(e, HybridEvents.BlockBreakBlockEvent.source));
        List<ItemStack> drops = WorldEvents.stacks(e, HybridEvents.BlockBreakBlockEvent.drops);
        List<ItemStack> before = BlockSystemEvents.copy(drops);
        var event = new BlockBreakBlockEvent(block, source, drops);
        return EventStates.Fire.of(e, event, () -> {
            if (!event.getDrops().equals(before)) {
                WorldEvents.setStacks(e.get(ADDRESS, HybridEvents.BlockBreakBlockEvent.drops_out), event.getDrops());
            }
        });
    }

    private static Events.State progress(MemorySegment e) {
        VWorld w = BlockSystemEvents.w(e, HybridEvents.BreakProgressEvent.world);
        if (w == null || !Events.listens(BlockBreakProgressUpdateEvent.class)) {
            return null;
        }
        Entity entity = WorldEvents.entity(w, uuid(e, HybridEvents.BreakProgressEvent.entity), null);
        if (entity == null) {
            return null;
        }
        return EventStates.Fire.of(
                e,
                new BlockBreakProgressUpdateEvent(
                        block(w, pos(e, HybridEvents.BreakProgressEvent.pos)),
                        e.get(JAVA_FLOAT, HybridEvents.BreakProgressEvent.progress),
                        entity));
    }

    private static Events.State preDispense(MemorySegment e) {
        VWorld w = BlockSystemEvents.w(e, HybridEvents.PreDispenseEvent.world);
        if (w == null || !Events.listens(BlockPreDispenseEvent.class)) {
            return null;
        }
        return EventStates.Fire.of(
                e,
                new BlockPreDispenseEvent(
                        block(w, pos(e, HybridEvents.PreDispenseEvent.pos)),
                        WorldEvents.stack(e, HybridEvents.PreDispenseEvent.item),
                        e.get(JAVA_INT, HybridEvents.PreDispenseEvent.slot)));
    }

    private static Events.State shear(MemorySegment e) {
        VWorld w = BlockSystemEvents.w(e, HybridEvents.ShearBlockEvent.world);
        Player player = Layer.server.players.get(uuid(e, HybridEvents.ShearBlockEvent.player));
        if (w == null || player == null || !Events.listens(PlayerShearBlockEvent.class)) {
            return null;
        }
        List<ItemStack> drops = WorldEvents.stacks(e, HybridEvents.ShearBlockEvent.drops);
        List<ItemStack> before = BlockSystemEvents.copy(drops);
        EquipmentSlot hand =
                e.get(JAVA_INT, HybridEvents.ShearBlockEvent.hand) == 0 ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        var event = new PlayerShearBlockEvent(
                player,
                block(w, pos(e, HybridEvents.ShearBlockEvent.pos)),
                WorldEvents.stack(e, HybridEvents.ShearBlockEvent.item),
                hand,
                drops);
        return EventStates.Fire.of(e, event, () -> {
            if (!event.getDrops().equals(before)) {
                WorldEvents.setStacks(e.get(ADDRESS, HybridEvents.ShearBlockEvent.drops_out), event.getDrops());
            }
        });
    }

    private static Events.State target(MemorySegment e) {
        VWorld w = BlockSystemEvents.w(e, HybridEvents.TargetHitEvent.world);
        if (w == null || !Events.listens(TargetHitEvent.class)) {
            return null;
        }
        if (!(WorldEvents.entity(w, uuid(e, HybridEvents.TargetHitEvent.projectile), null)
                instanceof Projectile projectile)) {
            return null;
        }
        var event = new TargetHitEvent(
                projectile,
                block(w, pos(e, HybridEvents.TargetHitEvent.pos)),
                WorldEvents.face(e.get(JAVA_INT, HybridEvents.TargetHitEvent.face)),
                e.get(JAVA_INT, HybridEvents.TargetHitEvent.signal));
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.TargetHitEvent.signal, event.getSignalStrength()));
    }

    private static Events.State destroy(MemorySegment e) {
        VWorld w = BlockSystemEvents.w(e, HybridEvents.BlockDestroyEvent.world);
        if (w == null || !Events.listens(BlockDestroyEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.BlockDestroyEvent.pos));
        var event = new BlockDestroyEvent(
                block,
                VBlockData.of(e.get(JAVA_INT, HybridEvents.BlockDestroyEvent.new_state)),
                VBlockData.of(e.get(JAVA_INT, HybridEvents.BlockDestroyEvent.old_state)),
                0,
                e.get(JAVA_INT, HybridEvents.BlockDestroyEvent.drops) != 0);
        event.setPlayEffect(e.get(JAVA_INT, HybridEvents.BlockDestroyEvent.effect) != 0);
        return EventStates.Fire.of(e, event, () -> {
            e.set(JAVA_INT, HybridEvents.BlockDestroyEvent.drops, event.willDrop() ? 1 : 0);
            e.set(JAVA_INT, HybridEvents.BlockDestroyEvent.effect, event.playEffect() ? 1 : 0);
        });
    }

    private static Events.State compost(MemorySegment e) {
        VWorld w = BlockSystemEvents.w(e, HybridEvents.CompostEvent.world);
        if (w == null || !Events.listens(CompostItemEvent.class)) {
            return null;
        }
        var event = new CompostItemEvent(
                block(w, pos(e, HybridEvents.CompostEvent.pos)),
                WorldEvents.stack(e, HybridEvents.CompostEvent.item),
                e.get(JAVA_INT, HybridEvents.CompostEvent.raise) != 0 ? 1 : 0);
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.CompostEvent.raise, event.getLevelsToRaise() > 0 ? 1 : 0));
    }
}
