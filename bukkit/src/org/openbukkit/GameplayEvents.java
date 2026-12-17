// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import com.destroystokyo.paper.event.entity.ExperienceOrbMergeEvent;
import com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent;
import com.destroystokyo.paper.event.entity.PreSpawnerSpawnEvent;
import io.papermc.paper.event.entity.EntityDamageItemEvent;
import io.papermc.paper.event.entity.EntityEquipmentChangedEvent;
import io.papermc.paper.event.entity.EntityToggleSitEvent;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityExhaustionEvent;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.entity.EntityToggleSwimEvent;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerItemBreakEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemMendEvent;
import org.bukkit.event.player.PlayerLevelChangeEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.openbukkit.abi.HybridEvents;

/**
 * Native gameplay events (events 1.3) → Bukkit events: exhaustion, item durability, breaking
 * and mending, experience levels, gliding, swimming and sitting, item despawning and merging,
 * spawn attempts and fishing.
 */
final class GameplayEvents {
    private GameplayEvents() {}

    static void kinds(Map<Class<? extends Event>, Integer> m) {
        m.put(EntityExhaustionEvent.class, HybridEvents.event.ENTITY_EXHAUSTION);
        m.put(PlayerItemDamageEvent.class, HybridEvents.event.ITEM_DAMAGE);
        m.put(EntityDamageItemEvent.class, HybridEvents.event.ITEM_DAMAGE);
        m.put(PlayerItemBreakEvent.class, HybridEvents.event.ITEM_BREAK);
        m.put(PlayerItemMendEvent.class, HybridEvents.event.PLAYER_ITEM_MEND);
        m.put(PlayerLevelChangeEvent.class, HybridEvents.event.PLAYER_LEVEL_CHANGE);
        m.put(EntityToggleGlideEvent.class, HybridEvents.event.ENTITY_TOGGLE);
        m.put(EntityToggleSwimEvent.class, HybridEvents.event.ENTITY_TOGGLE);
        m.put(EntityToggleSitEvent.class, HybridEvents.event.ENTITY_TOGGLE);
        m.put(ItemDespawnEvent.class, HybridEvents.event.ITEM_DESPAWN);
        m.put(ItemMergeEvent.class, HybridEvents.event.ENTITY_MERGE);
        m.put(ExperienceOrbMergeEvent.class, HybridEvents.event.ENTITY_MERGE);
        m.put(PreCreatureSpawnEvent.class, HybridEvents.event.PRE_CREATURE_SPAWN);
        m.put(PreSpawnerSpawnEvent.class, HybridEvents.event.PRE_CREATURE_SPAWN);
        m.put(PlayerFishEvent.class, HybridEvents.event.PLAYER_FISH);
        m.put(EntityEquipmentChangedEvent.class, HybridEvents.event.EQUIPMENT_CHANGE);
    }

    static Events.State create(int kind, MemorySegment h) {
        return switch (kind) {
            case HybridEvents.event.ENTITY_EXHAUSTION -> exhaustion(h.reinterpret(HybridEvents.ExhaustionEvent.SIZE));
            case HybridEvents.event.ITEM_DAMAGE -> itemDamage(h.reinterpret(HybridEvents.ItemDamageEvent.SIZE));
            case HybridEvents.event.ITEM_BREAK -> itemBreak(h.reinterpret(HybridEvents.EntityItemEvent.SIZE));
            case HybridEvents.event.PLAYER_ITEM_MEND -> mend(h.reinterpret(HybridEvents.ItemMendEvent.SIZE));
            case HybridEvents.event.PLAYER_LEVEL_CHANGE -> level(h.reinterpret(HybridEvents.LevelChangeEvent.SIZE));
            case HybridEvents.event.ENTITY_TOGGLE -> toggle(h.reinterpret(HybridEvents.EntityToggleEvent.SIZE));
            case HybridEvents.event.ITEM_DESPAWN -> despawn(h.reinterpret(HybridEvents.EntityEvent.SIZE));
            case HybridEvents.event.ENTITY_MERGE -> merge(h.reinterpret(HybridEvents.MergeEvent.SIZE));
            case HybridEvents.event.PRE_CREATURE_SPAWN -> preSpawn(h.reinterpret(HybridEvents.PreSpawnEvent.SIZE));
            case HybridEvents.event.PLAYER_FISH -> fish(h.reinterpret(HybridEvents.FishEvent.SIZE));
            case HybridEvents.event.EQUIPMENT_CHANGE -> equipment(h.reinterpret(HybridEvents.EquipmentChangeEvent.SIZE));
            default -> null;
        };
    }

    private static Entity entity(MemorySegment e, long offset) {
        return EntityEvents.entity(e, offset);
    }

    /** One slot of an {@code EntityEquipmentChangedEvent}. */
    private record Change(ItemStack oldItem, ItemStack newItem)
            implements EntityEquipmentChangedEvent.EquipmentChange {}

    /** The changed slots in {@code EquipmentSlot} order, the stacks as copies. */
    private static Events.State equipment(MemorySegment e) {
        if (!Events.listens(EntityEquipmentChangedEvent.class)
                || !(entity(e, HybridEvents.EquipmentChangeEvent.entity) instanceof LivingEntity who)) {
            return null;
        }
        long size = HybridEvents.EquipmentChange.SIZE;
        int n = WorldEvents.count(e, HybridEvents.EquipmentChangeEvent.changes);
        MemorySegment list = WorldEvents.items(e, HybridEvents.EquipmentChangeEvent.changes, size);
        Map<EquipmentSlot, EntityEquipmentChangedEvent.EquipmentChange> changes = new java.util.LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            MemorySegment c = list.asSlice(i * size, size);
            EquipmentSlot slot = switch (c.get(JAVA_INT, HybridEvents.EquipmentChange.slot)) {
                case 0 -> EquipmentSlot.HAND;
                case 1 -> EquipmentSlot.OFF_HAND;
                case 2 -> EquipmentSlot.FEET;
                case 3 -> EquipmentSlot.LEGS;
                case 4 -> EquipmentSlot.CHEST;
                case 5 -> EquipmentSlot.HEAD;
                case 6 -> EquipmentSlot.BODY;
                case 7 -> EquipmentSlot.SADDLE;
                default -> null;
            };
            if (slot != null) {
                changes.put(
                        slot,
                        new Change(
                                WorldEvents.stack(c, HybridEvents.EquipmentChange.old_item),
                                WorldEvents.stack(c, HybridEvents.EquipmentChange.new_item)));
            }
        }
        return changes.isEmpty() ? null : EventStates.Fire.of(e, new EntityEquipmentChangedEvent(who, changes));
    }

    private static Events.State exhaustion(MemorySegment e) {
        if (!Events.listens(EntityExhaustionEvent.class)
                || !(entity(e, HybridEvents.ExhaustionEvent.player) instanceof HumanEntity who)) {
            return null;
        }
        EntityExhaustionEvent event = new EntityExhaustionEvent(
                who,
                exhaustionReason(e.get(JAVA_INT, HybridEvents.ExhaustionEvent.reason)),
                e.get(JAVA_FLOAT, HybridEvents.ExhaustionEvent.amount));
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_FLOAT, HybridEvents.ExhaustionEvent.amount, event.getExhaustion()));
    }

    private static EntityExhaustionEvent.ExhaustionReason exhaustionReason(int r) {
        return switch (r) {
            case HybridEvents.exhaustion_reason.BLOCK_MINED -> EntityExhaustionEvent.ExhaustionReason.BLOCK_MINED;
            case HybridEvents.exhaustion_reason.HUNGER_EFFECT -> EntityExhaustionEvent.ExhaustionReason.HUNGER_EFFECT;
            case HybridEvents.exhaustion_reason.DAMAGED -> EntityExhaustionEvent.ExhaustionReason.DAMAGED;
            case HybridEvents.exhaustion_reason.ATTACK -> EntityExhaustionEvent.ExhaustionReason.ATTACK;
            case HybridEvents.exhaustion_reason.JUMP_SPRINT -> EntityExhaustionEvent.ExhaustionReason.JUMP_SPRINT;
            case HybridEvents.exhaustion_reason.JUMP -> EntityExhaustionEvent.ExhaustionReason.JUMP;
            case HybridEvents.exhaustion_reason.SWIM -> EntityExhaustionEvent.ExhaustionReason.SWIM;
            case HybridEvents.exhaustion_reason.WALK_UNDERWATER -> EntityExhaustionEvent.ExhaustionReason.WALK_UNDERWATER;
            case HybridEvents.exhaustion_reason.WALK_ON_WATER -> EntityExhaustionEvent.ExhaustionReason.WALK_ON_WATER;
            case HybridEvents.exhaustion_reason.CROUCH -> EntityExhaustionEvent.ExhaustionReason.CROUCH;
            case HybridEvents.exhaustion_reason.WALK -> EntityExhaustionEvent.ExhaustionReason.WALK;
            case HybridEvents.exhaustion_reason.REGEN -> EntityExhaustionEvent.ExhaustionReason.REGEN;
            case HybridEvents.exhaustion_reason.SPRINT -> EntityExhaustionEvent.ExhaustionReason.SPRINT;
            default -> EntityExhaustionEvent.ExhaustionReason.UNKNOWN;
        };
    }

    private static Events.State itemDamage(MemorySegment e) {
        Entity who = entity(e, HybridEvents.ItemDamageEvent.entity);
        ItemStack item = WorldEvents.stack(e, HybridEvents.ItemDamageEvent.item);
        int damage = e.get(JAVA_INT, HybridEvents.ItemDamageEvent.damage);
        if (who instanceof Player p) {
            if (!Events.listens(PlayerItemDamageEvent.class)) {
                return null;
            }
            PlayerItemDamageEvent event =
                    new PlayerItemDamageEvent(p, item, damage, e.get(JAVA_INT, HybridEvents.ItemDamageEvent.original));
            return EventStates.Fire.of(
                    e, event, () -> e.set(JAVA_INT, HybridEvents.ItemDamageEvent.damage, event.getDamage()));
        }
        if (who == null || !Events.listens(EntityDamageItemEvent.class)) {
            return null;
        }
        EntityDamageItemEvent event = new EntityDamageItemEvent(who, item, damage);
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.ItemDamageEvent.damage, event.getDamage()));
    }

    private static Events.State itemBreak(MemorySegment e) {
        if (!Events.listens(PlayerItemBreakEvent.class)
                || !(entity(e, HybridEvents.EntityItemEvent.entity) instanceof Player p)) {
            return null;
        }
        return EventStates.Fire.of(
                e, new PlayerItemBreakEvent(p, WorldEvents.stack(e, HybridEvents.EntityItemEvent.item)));
    }

    private static EquipmentSlot slot(int s) {
        return switch (s) {
            case 1 -> EquipmentSlot.OFF_HAND;
            case 2 -> EquipmentSlot.FEET;
            case 3 -> EquipmentSlot.LEGS;
            case 4 -> EquipmentSlot.CHEST;
            case 5 -> EquipmentSlot.HEAD;
            case 6 -> EquipmentSlot.BODY;
            case 7 -> EquipmentSlot.SADDLE;
            default -> EquipmentSlot.HAND;
        };
    }

    private static Events.State mend(MemorySegment e) {
        if (!Events.listens(PlayerItemMendEvent.class)
                || !(entity(e, HybridEvents.ItemMendEvent.player) instanceof Player p)
                || !(entity(e, HybridEvents.ItemMendEvent.orb) instanceof ExperienceOrb orb)) {
            return null;
        }
        PlayerItemMendEvent event = new PlayerItemMendEvent(
                p,
                WorldEvents.stack(e, HybridEvents.ItemMendEvent.item),
                slot(e.get(JAVA_INT, HybridEvents.ItemMendEvent.slot)),
                orb,
                e.get(JAVA_INT, HybridEvents.ItemMendEvent.repair),
                e.get(JAVA_INT, HybridEvents.ItemMendEvent.experience));
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.ItemMendEvent.repair, event.getRepairAmount()));
    }

    private static Events.State level(MemorySegment e) {
        if (!Events.listens(PlayerLevelChangeEvent.class)
                || !(entity(e, HybridEvents.LevelChangeEvent.player) instanceof Player p)) {
            return null;
        }
        return EventStates.Fire.of(
                e,
                new PlayerLevelChangeEvent(
                        p,
                        e.get(JAVA_INT, HybridEvents.LevelChangeEvent.old_level),
                        e.get(JAVA_INT, HybridEvents.LevelChangeEvent.new_level)));
    }

    private static Events.State toggle(MemorySegment e) {
        Entity who = entity(e, HybridEvents.EntityToggleEvent.entity);
        boolean on = e.get(JAVA_INT, HybridEvents.EntityToggleEvent.on) != 0;
        if (who == null) {
            return null;
        }
        Event event = switch (e.get(JAVA_INT, HybridEvents.EntityToggleEvent.toggle)) {
            case HybridEvents.toggle_kind.GLIDE ->
                Events.listens(EntityToggleGlideEvent.class) && who instanceof LivingEntity l
                        ? new EntityToggleGlideEvent(l, on)
                        : null;
            case HybridEvents.toggle_kind.SWIM ->
                Events.listens(EntityToggleSwimEvent.class) && who instanceof LivingEntity l
                        ? new EntityToggleSwimEvent(l, on)
                        : null;
            case HybridEvents.toggle_kind.SIT ->
                Events.listens(EntityToggleSitEvent.class) ? new EntityToggleSitEvent(who, on) : null;
            default -> null;
        };
        return EventStates.Fire.of(e, event);
    }

    private static Events.State despawn(MemorySegment e) {
        if (!Events.listens(ItemDespawnEvent.class)
                || !(entity(e, HybridEvents.EntityEvent.entity) instanceof Item item)) {
            return null;
        }
        return EventStates.Fire.of(e, new ItemDespawnEvent(item, item.getLocation()));
    }

    private static Events.State merge(MemorySegment e) {
        Entity source = entity(e, HybridEvents.MergeEvent.entity);
        Entity target = entity(e, HybridEvents.MergeEvent.target);
        if (source instanceof Item from && target instanceof Item to && Events.listens(ItemMergeEvent.class)) {
            return EventStates.Fire.of(e, new ItemMergeEvent(from, to));
        }
        if (source instanceof ExperienceOrb from
                && target instanceof ExperienceOrb to
                && Events.listens(ExperienceOrbMergeEvent.class)) {
            return EventStates.Fire.of(e, new ExperienceOrbMergeEvent(to, from));
        }
        return null;
    }

    private static Events.State preSpawn(MemorySegment e) {
        Location at = Events.location(e, HybridEvents.PreSpawnEvent.at);
        EntityType type = VEntity.typeOf(WorldEvents.key(e, HybridEvents.PreSpawnEvent.kind));
        if (at.getWorld() == null || type == null) {
            return null;
        }
        PreCreatureSpawnEvent event;
        if (e.get(JAVA_INT, HybridEvents.PreSpawnEvent.reason) == HybridEvents.spawn_reason.SPAWNER) {
            if (!Events.listens(PreSpawnerSpawnEvent.class) && !Events.listens(PreCreatureSpawnEvent.class)) {
                return null;
            }
            int[] p = WorldEvents.pos(e, HybridEvents.PreSpawnEvent.spawner);
            event = new PreSpawnerSpawnEvent(at, type, new Location(at.getWorld(), p[0], p[1], p[2]));
        } else {
            if (!Events.listens(PreCreatureSpawnEvent.class)) {
                return null;
            }
            event = new PreCreatureSpawnEvent(at, type, CreatureSpawnEvent.SpawnReason.NATURAL);
        }
        PreCreatureSpawnEvent ev = event;
        return EventStates.Fire.of(
                e, ev, () -> e.set(JAVA_INT, HybridEvents.PreSpawnEvent.abort, ev.shouldAbortSpawn() ? 1 : 0));
    }

    private static Events.State fish(MemorySegment e) {
        if (!Events.listens(PlayerFishEvent.class) || !(entity(e, HybridEvents.FishEvent.player) instanceof Player p)) {
            return null;
        }
        Entity hookEntity = entity(e, HybridEvents.FishEvent.hook);
        FishHook hook = hookEntity instanceof FishHook f ? f : null;
        Entity caught = entity(e, HybridEvents.FishEvent.caught);
        PlayerFishEvent.State state = switch (e.get(JAVA_INT, HybridEvents.FishEvent.state)) {
            case HybridEvents.fish_state.CAUGHT_ENTITY -> PlayerFishEvent.State.CAUGHT_ENTITY;
            case HybridEvents.fish_state.CAUGHT_FISH -> PlayerFishEvent.State.CAUGHT_FISH;
            case HybridEvents.fish_state.IN_GROUND -> PlayerFishEvent.State.IN_GROUND;
            case HybridEvents.fish_state.REEL_IN -> PlayerFishEvent.State.REEL_IN;
            default -> PlayerFishEvent.State.FISHING;
        };
        java.util.UUID caughtId = Events.uuid(e, HybridEvents.FishEvent.caught);
        if (state == PlayerFishEvent.State.CAUGHT_FISH
                && caught == null
                && !caughtId.equals(WorldEvents.NIL)
                && p.getWorld() instanceof VWorld w) {
            // The catch is not in the world yet.
            caught = VEntity.pending(w, caughtId, EntityType.ITEM, hook != null ? hook.getLocation() : p.getLocation());
        }
        EquipmentSlot hand =
                e.get(JAVA_INT, HybridEvents.FishEvent.hand) == 1 ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND;
        PlayerFishEvent event = new PlayerFishEvent(p, caught, hook, hand, state);
        event.setExpToDrop(e.get(JAVA_INT, HybridEvents.FishEvent.experience));
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.FishEvent.experience, event.getExpToDrop()));
    }
}
