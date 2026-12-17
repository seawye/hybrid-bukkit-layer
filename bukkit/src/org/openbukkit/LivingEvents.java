// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.openbukkit.Events.uuid;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.ThrownPotion;
import org.bukkit.event.Event;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityCombustByBlockEvent;
import org.bukkit.event.entity.EntityCombustByEntityEvent;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridEvents;

/**
 * Native events of living things → Bukkit events: food level, regained health, catching fire,
 * bow shots, entities changing blocks, splash potions and area effect clouds.
 */
final class LivingEvents {
    private LivingEvents() {}

    static void kinds(Map<Class<? extends Event>, Integer> m) {
        m.put(FoodLevelChangeEvent.class, HybridEvents.event.PLAYER_FOOD_LEVEL_CHANGE);
        m.put(EntityRegainHealthEvent.class, HybridEvents.event.ENTITY_REGAIN_HEALTH);
        m.put(EntityCombustEvent.class, HybridEvents.event.ENTITY_COMBUST);
        m.put(EntityCombustByEntityEvent.class, HybridEvents.event.ENTITY_COMBUST);
        m.put(EntityCombustByBlockEvent.class, HybridEvents.event.ENTITY_COMBUST);
        m.put(EntityShootBowEvent.class, HybridEvents.event.ENTITY_SHOOT_BOW);
        m.put(EntityChangeBlockEvent.class, HybridEvents.event.ENTITY_CHANGE_BLOCK);
        m.put(PotionSplashEvent.class, HybridEvents.event.POTION_SPLASH);
        m.put(AreaEffectCloudApplyEvent.class, HybridEvents.event.AREA_EFFECT_CLOUD_APPLY);
    }

    static Events.State create(int kind, MemorySegment h) {
        return switch (kind) {
            case HybridEvents.event.PLAYER_FOOD_LEVEL_CHANGE -> food(h.reinterpret(HybridEvents.FoodLevelEvent.SIZE));
            case HybridEvents.event.ENTITY_REGAIN_HEALTH -> regain(h.reinterpret(HybridEvents.RegainHealthEvent.SIZE));
            case HybridEvents.event.ENTITY_COMBUST -> combust(h.reinterpret(HybridEvents.CombustEvent.SIZE));
            case HybridEvents.event.ENTITY_SHOOT_BOW -> shoot(h.reinterpret(HybridEvents.ShootBowEvent.SIZE));
            case HybridEvents.event.ENTITY_CHANGE_BLOCK -> changeBlock(h.reinterpret(HybridEvents.ChangeBlockEvent.SIZE));
            case HybridEvents.event.POTION_SPLASH -> splash(h.reinterpret(HybridEvents.PotionSplashEvent.SIZE));
            case HybridEvents.event.AREA_EFFECT_CLOUD_APPLY -> cloud(h.reinterpret(HybridEvents.PotionSplashEvent.SIZE));
            default -> null;
        };
    }

    /** An entity of the event's world (the context's), a player wherever it is; null for none. */
    private static Entity entity(MemorySegment e, long offset) {
        UUID id = uuid(e, offset);
        if (id.equals(WorldEvents.NIL)) {
            return null;
        }
        VPlayer p = Layer.server.players.get(id);
        if (p != null) {
            return p;
        }
        VWorld w = WorldEvents.contextWorld();
        return w == null ? null : WorldEvents.entity(w, id, null);
    }

    private static Events.State food(MemorySegment e) {
        if (!Events.listens(FoodLevelChangeEvent.class)
                || !(Layer.server.players.get(uuid(e, HybridEvents.FoodLevelEvent.player)) instanceof HumanEntity who)) {
            return null;
        }
        var item = WorldEvents.stack(e, HybridEvents.FoodLevelEvent.item);
        var event = new FoodLevelChangeEvent(
                who,
                e.get(JAVA_INT, HybridEvents.FoodLevelEvent.food_level),
                item.getType().isAir() ? null : item);
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.FoodLevelEvent.food_level, event.getFoodLevel()));
    }

    private static Events.State regain(MemorySegment e) {
        Entity who = entity(e, HybridEvents.RegainHealthEvent.entity);
        if (who == null || !Events.listens(EntityRegainHealthEvent.class)) {
            return null;
        }
        EntityRegainHealthEvent.RegainReason reason = switch (e.get(JAVA_INT, HybridEvents.RegainHealthEvent.reason)) {
            case HybridEvents.regain_reason.REGEN -> EntityRegainHealthEvent.RegainReason.REGEN;
            case HybridEvents.regain_reason.SATIATED -> EntityRegainHealthEvent.RegainReason.SATIATED;
            case HybridEvents.regain_reason.EATING -> EntityRegainHealthEvent.RegainReason.EATING;
            case HybridEvents.regain_reason.ENDER_CRYSTAL -> EntityRegainHealthEvent.RegainReason.ENDER_CRYSTAL;
            case HybridEvents.regain_reason.MAGIC -> EntityRegainHealthEvent.RegainReason.MAGIC;
            case HybridEvents.regain_reason.MAGIC_REGEN -> EntityRegainHealthEvent.RegainReason.MAGIC_REGEN;
            case HybridEvents.regain_reason.WITHER_SPAWN -> EntityRegainHealthEvent.RegainReason.WITHER_SPAWN;
            case HybridEvents.regain_reason.WITHER -> EntityRegainHealthEvent.RegainReason.WITHER;
            default -> EntityRegainHealthEvent.RegainReason.CUSTOM;
        };
        boolean fast = NativeProps.hasEvents18() && e.get(JAVA_INT, HybridEvents.RegainHealthEvent.fast) != 0;
        var event =
                new EntityRegainHealthEvent(who, e.get(JAVA_FLOAT, HybridEvents.RegainHealthEvent.amount), reason, fast);
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_FLOAT, HybridEvents.RegainHealthEvent.amount, (float) event.getAmount()));
    }

    private static Events.State combust(MemorySegment e) {
        Entity who = entity(e, HybridEvents.CombustEvent.entity);
        if (who == null || !Events.listens(EntityCombustEvent.class)) {
            return null;
        }
        float seconds = e.get(JAVA_FLOAT, HybridEvents.CombustEvent.seconds);
        EntityCombustEvent event = switch (e.get(JAVA_INT, HybridEvents.CombustEvent.cause)) {
            case HybridEvents.combust_cause.ENTITY -> {
                Entity by = entity(e, HybridEvents.CombustEvent.combuster);
                yield by == null
                        ? new EntityCombustEvent(who, seconds)
                        : new EntityCombustByEntityEvent(by, who, seconds);
            }
            case HybridEvents.combust_cause.BLOCK ->
                who.getWorld() instanceof VWorld w
                        ? new EntityCombustByBlockEvent(
                                WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.CombustEvent.pos)), who, seconds)
                        : new EntityCombustEvent(who, seconds);
            default -> new EntityCombustEvent(who, seconds);
        };
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_FLOAT, HybridEvents.CombustEvent.seconds, event.getDuration()));
    }

    private static Events.State shoot(MemorySegment e) {
        if (!Events.listens(EntityShootBowEvent.class)
                || !(entity(e, HybridEvents.ShootBowEvent.shooter) instanceof LivingEntity shooter)
                || !(shooter.getWorld() instanceof VWorld w)) {
            return null;
        }
        Location at = shooter.getEyeLocation();
        Entity projectile = VEntity.pending(
                w,
                uuid(e, HybridEvents.ShootBowEvent.projectile),
                VEntity.typeOf(WorldEvents.key(e, HybridEvents.ShootBowEvent.projectile_kind)),
                at);
        EquipmentSlot hand = e.get(JAVA_INT, HybridEvents.ShootBowEvent.hand) == HybridCore.hand.OFF
                ? EquipmentSlot.OFF_HAND
                : EquipmentSlot.HAND;
        var event = new EntityShootBowEvent(
                shooter,
                WorldEvents.stack(e, HybridEvents.ShootBowEvent.bow),
                WorldEvents.stack(e, HybridEvents.ShootBowEvent.consumable),
                projectile,
                hand,
                e.get(JAVA_FLOAT, HybridEvents.ShootBowEvent.force),
                true);
        return EventStates.Fire.of(e, event);
    }

    private static Events.State changeBlock(MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.ChangeBlockEvent.world);
        if (w == null || !Events.listens(EntityChangeBlockEvent.class)) {
            return null;
        }
        UUID id = uuid(e, HybridEvents.ChangeBlockEvent.entity);
        VPlayer p = Layer.server.players.get(id);
        Entity who = p != null ? p : WorldEvents.entity(w, id, WorldEvents.key(e, HybridEvents.ChangeBlockEvent.kind));
        if (who == null) {
            return null;
        }
        Block block = WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.ChangeBlockEvent.pos));
        return EventStates.Fire.of(
                e,
                new EntityChangeBlockEvent(
                        who, block, VBlockData.of(e.get(JAVA_INT, HybridEvents.ChangeBlockEvent.state))));
    }

    /** The potion's reach: plugins may change the intensities (0 or less leaves an entity out). */
    private static Events.State splash(MemorySegment e) {
        if (!Events.listens(PotionSplashEvent.class)
                || !(entity(e, HybridEvents.PotionSplashEvent.potion) instanceof ThrownPotion potion)) {
            return null;
        }
        int n = WorldEvents.count(e, HybridEvents.PotionSplashEvent.entities);
        MemorySegment ids = WorldEvents.items(e, HybridEvents.PotionSplashEvent.entities, HybridCore.Uuid.SIZE);
        MemorySegment values = WorldEvents.items(e, HybridEvents.PotionSplashEvent.intensities, JAVA_DOUBLE.byteSize());
        Map<LivingEntity, Double> affected = new HashMap<>();
        LivingEntity[] order = new LivingEntity[n];
        for (int i = 0; i < n; i++) {
            if (entity(ids, i * HybridCore.Uuid.SIZE) instanceof LivingEntity l) {
                order[i] = l;
                affected.put(l, values.getAtIndex(JAVA_DOUBLE, i));
            }
        }
        var event = new PotionSplashEvent(potion, affected);
        return EventStates.Fire.of(e, event, () -> {
            for (int i = 0; i < n; i++) {
                if (order[i] != null) {
                    values.setAtIndex(JAVA_DOUBLE, i, Math.max(0, event.getIntensity(order[i])));
                }
            }
        });
    }

    /**
     * An area effect cloud about to affect the living entities in reach (the splash record:
     * {@code potion} is the cloud). Those a plugin removes from the list get intensity 0.
     */
    private static Events.State cloud(MemorySegment e) {
        if (!Events.listens(AreaEffectCloudApplyEvent.class)
                || !(entity(e, HybridEvents.PotionSplashEvent.potion) instanceof AreaEffectCloud cloud)) {
            return null;
        }
        int n = WorldEvents.count(e, HybridEvents.PotionSplashEvent.entities);
        MemorySegment ids = WorldEvents.items(e, HybridEvents.PotionSplashEvent.entities, HybridCore.Uuid.SIZE);
        MemorySegment values = WorldEvents.items(e, HybridEvents.PotionSplashEvent.intensities, JAVA_DOUBLE.byteSize());
        LivingEntity[] order = new LivingEntity[n];
        List<LivingEntity> affected = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (entity(ids, i * HybridCore.Uuid.SIZE) instanceof LivingEntity l) {
                order[i] = l;
                affected.add(l);
            }
        }
        var event = new AreaEffectCloudApplyEvent(cloud, affected);
        return EventStates.Fire.of(e, event, () -> {
            for (int i = 0; i < n; i++) {
                values.setAtIndex(
                        JAVA_DOUBLE,
                        i,
                        order[i] != null && event.getAffectedEntities().contains(order[i]) ? 1 : 0);
            }
        });
    }
}
