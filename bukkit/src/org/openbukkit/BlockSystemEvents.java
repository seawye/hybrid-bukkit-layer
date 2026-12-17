// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.openbukkit.Events.str;
import static org.openbukkit.Events.uuid;
import static org.openbukkit.Events.world;
import static org.openbukkit.WorldEvents.block;
import static org.openbukkit.WorldEvents.pos;

import com.destroystokyo.paper.event.block.BeaconEffectEvent;
import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import io.papermc.paper.event.block.BeaconActivatedEvent;
import io.papermc.paper.event.block.BeaconDeactivatedEvent;
import io.papermc.paper.event.block.BellRevealRaiderEvent;
import io.papermc.paper.event.block.BlockBreakBlockEvent;
import io.papermc.paper.event.block.BlockBreakProgressUpdateEvent;
import io.papermc.paper.event.block.BlockFailedDispenseEvent;
import io.papermc.paper.event.block.BlockPreDispenseEvent;
import io.papermc.paper.event.block.CompostItemEvent;
import io.papermc.paper.event.block.DragonEggFormEvent;
import io.papermc.paper.event.block.PlayerShearBlockEvent;
import io.papermc.paper.event.block.TargetHitEvent;
import io.papermc.paper.event.block.VaultChangeStateEvent;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.bukkit.GameEvent;
import org.bukkit.Instrument;
import org.bukkit.NamespacedKey;
import org.bukkit.Note;
import org.bukkit.Registry;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.type.Vault;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Raider;
import org.bukkit.event.Event;
import org.bukkit.event.block.BellResonateEvent;
import org.bukkit.event.block.BellRingEvent;
import org.bukkit.event.block.BlockCanBuildEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockDispenseArmorEvent;
import org.bukkit.event.block.BlockDispenseLootEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.block.BlockShearEntityEvent;
import org.bukkit.event.block.CauldronLevelChangeEvent;
import org.bukkit.event.block.EntityBlockFormEvent;
import org.bukkit.event.block.FluidLevelChangeEvent;
import org.bukkit.event.block.MoistureChangeEvent;
import org.bukkit.event.block.NotePlayEvent;
import org.bukkit.event.block.SculkBloomEvent;
import org.bukkit.event.block.SpongeAbsorbEvent;
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.block.VaultDisplayItemEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridEvents;
import org.openbukkit.jvm.Native;

/**
 * Native block events of ABI 1.2 → Bukkit and Paper block events: redstone, note blocks, bells,
 * TNT, sponges, cauldrons, physics, digging, dispensers, vibrations, vaults, beacons, targets,
 * composters and more.
 */
final class BlockSystemEvents {
    private BlockSystemEvents() {}

    static void kinds(Map<Class<? extends Event>, Integer> m) {
        m.put(BlockRedstoneEvent.class, HybridEvents.event.BLOCK_REDSTONE);
        m.put(NotePlayEvent.class, HybridEvents.event.NOTE_PLAY);
        m.put(BellRingEvent.class, HybridEvents.event.BELL_RING);
        m.put(io.papermc.paper.event.block.BellRingEvent.class, HybridEvents.event.BELL_RING);
        m.put(BellResonateEvent.class, HybridEvents.event.BELL_RESONATE);
        m.put(BellRevealRaiderEvent.class, HybridEvents.event.BELL_RESONATE);
        m.put(TNTPrimeEvent.class, HybridEvents.event.TNT_PRIME);
        m.put(com.destroystokyo.paper.event.block.TNTPrimeEvent.class, HybridEvents.event.TNT_PRIME);
        m.put(SpongeAbsorbEvent.class, HybridEvents.event.SPONGE_ABSORB);
        m.put(MoistureChangeEvent.class, HybridEvents.event.MOISTURE_CHANGE);
        m.put(CauldronLevelChangeEvent.class, HybridEvents.event.CAULDRON_LEVEL_CHANGE);
        m.put(FluidLevelChangeEvent.class, HybridEvents.event.FLUID_LEVEL_CHANGE);
        m.put(BlockPhysicsEvent.class, HybridEvents.event.BLOCK_PHYSICS);
        m.put(BlockDamageEvent.class, HybridEvents.event.BLOCK_DAMAGE);
        m.put(BlockDamageAbortEvent.class, HybridEvents.event.BLOCK_DAMAGE_ABORT);
        m.put(BlockCanBuildEvent.class, HybridEvents.event.BLOCK_CAN_BUILD);
        m.put(BlockDispenseArmorEvent.class, HybridEvents.event.BLOCK_DISPENSE_ARMOR);
        m.put(BlockShearEntityEvent.class, HybridEvents.event.BLOCK_SHEAR_ENTITY);
        m.put(BlockDispenseLootEvent.class, HybridEvents.event.BLOCK_DISPENSE_LOOT);
        m.put(EntityBlockFormEvent.class, HybridEvents.event.ENTITY_BLOCK_FORM);
        m.put(SculkBloomEvent.class, HybridEvents.event.SCULK_BLOOM);
        m.put(VaultDisplayItemEvent.class, HybridEvents.event.VAULT_DISPLAY_ITEM);
        m.put(VaultChangeStateEvent.class, HybridEvents.event.VAULT_CHANGE_STATE);
        m.put(BeaconActivatedEvent.class, HybridEvents.event.BEACON_ACTIVATE);
        m.put(BeaconDeactivatedEvent.class, HybridEvents.event.BEACON_DEACTIVATE);
        m.put(BeaconEffectEvent.class, HybridEvents.event.BEACON_APPLY_EFFECT);
        m.put(BlockBreakBlockEvent.class, HybridEvents.event.BLOCK_BREAK_BLOCK);
        m.put(BlockBreakProgressUpdateEvent.class, HybridEvents.event.BLOCK_BREAK_PROGRESS);
        m.put(BlockFailedDispenseEvent.class, HybridEvents.event.BLOCK_FAILED_DISPENSE);
        m.put(BlockPreDispenseEvent.class, HybridEvents.event.BLOCK_PRE_DISPENSE);
        m.put(DragonEggFormEvent.class, HybridEvents.event.DRAGON_EGG_FORM);
        m.put(PlayerShearBlockEvent.class, HybridEvents.event.PLAYER_SHEAR_BLOCK);
        m.put(TargetHitEvent.class, HybridEvents.event.TARGET_HIT);
        m.put(BlockDestroyEvent.class, HybridEvents.event.BLOCK_DESTROY);
        m.put(CompostItemEvent.class, HybridEvents.event.COMPOST_ITEM);
    }

    static Events.State create(int kind, MemorySegment h) {
        return switch (kind) {
            case HybridEvents.event.BLOCK_REDSTONE -> redstone(h.reinterpret(HybridEvents.RedstoneEvent.SIZE));
            case HybridEvents.event.NOTE_PLAY -> note(h.reinterpret(HybridEvents.NotePlayEvent.SIZE));
            case HybridEvents.event.BELL_RING -> bell(h.reinterpret(HybridEvents.BellRingEvent.SIZE));
            case HybridEvents.event.BELL_RESONATE -> resonate(h.reinterpret(HybridEvents.BellResonateEvent.SIZE));
            case HybridEvents.event.TNT_PRIME -> tnt(h.reinterpret(HybridEvents.TntPrimeEvent.SIZE));
            case HybridEvents.event.SPONGE_ABSORB -> sponge(h.reinterpret(HybridEvents.SpongeAbsorbEvent.SIZE));
            case HybridEvents.event.MOISTURE_CHANGE,
                    HybridEvents.event.FLUID_LEVEL_CHANGE,
                    HybridEvents.event.DRAGON_EGG_FORM -> change(kind, h.reinterpret(HybridEvents.BlockChangeEvent.SIZE));
            case HybridEvents.event.CAULDRON_LEVEL_CHANGE -> cauldron(h.reinterpret(HybridEvents.CauldronEvent.SIZE));
            case HybridEvents.event.BLOCK_PHYSICS -> physics(h.reinterpret(HybridEvents.PhysicsEvent.SIZE));
            case HybridEvents.event.BLOCK_DAMAGE, HybridEvents.event.BLOCK_DAMAGE_ABORT ->
                damage(kind, h.reinterpret(HybridEvents.BlockDamageEvent.SIZE));
            case HybridEvents.event.BLOCK_CAN_BUILD -> canBuild(h.reinterpret(HybridEvents.CanBuildEvent.SIZE));
            case HybridEvents.event.BLOCK_DISPENSE_ARMOR, HybridEvents.event.BLOCK_SHEAR_ENTITY ->
                dispenseEntity(kind, h.reinterpret(HybridEvents.DispenseEntityEvent.SIZE));
            case HybridEvents.event.BLOCK_DISPENSE_LOOT -> dispenseLoot(h.reinterpret(HybridEvents.LootEvent.SIZE));
            case HybridEvents.event.ENTITY_BLOCK_FORM -> entityForm(h.reinterpret(HybridEvents.EntityBlockFormEvent.SIZE));
            case HybridEvents.event.SCULK_BLOOM -> bloom(h.reinterpret(HybridEvents.SculkBloomEvent.SIZE));
            case HybridEvents.event.VAULT_DISPLAY_ITEM -> vaultItem(h.reinterpret(HybridEvents.BlockItemEvent.SIZE));
            case HybridEvents.event.VAULT_CHANGE_STATE ->
                vaultState(h.reinterpret(HybridEvents.PlayerBlockChangeEvent.SIZE));
            case HybridEvents.event.BEACON_ACTIVATE,
                    HybridEvents.event.BEACON_DEACTIVATE,
                    HybridEvents.event.BLOCK_FAILED_DISPENSE ->
                plain(kind, h.reinterpret(HybridEvents.PlayerBlockEvent.SIZE));
            case HybridEvents.event.BEACON_APPLY_EFFECT -> beacon(h.reinterpret(HybridEvents.BeaconApplyEvent.SIZE));
            default -> BlockSystemEventsMore.create(kind, h);
        };
    }

    static VWorld w(MemorySegment e, long worldOffset) {
        return world(e, worldOffset);
    }

    private static Events.State redstone(MemorySegment e) {
        VWorld w = w(e, HybridEvents.RedstoneEvent.world);
        if (w == null || !Events.listens(BlockRedstoneEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.RedstoneEvent.pos));
        var event = new BlockRedstoneEvent(
                block,
                e.get(JAVA_INT, HybridEvents.RedstoneEvent.old_power),
                e.get(JAVA_INT, HybridEvents.RedstoneEvent.new_power));
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.RedstoneEvent.new_power, event.getNewCurrent()));
    }

    /** The Bukkit instrument of a note block's {@code instrument} value. */
    static Instrument instrument(String name) {
        return switch (name) {
            case "harp" -> Instrument.PIANO;
            case "basedrum" -> Instrument.BASS_DRUM;
            case "snare" -> Instrument.SNARE_DRUM;
            case "hat" -> Instrument.STICKS;
            case "bass" -> Instrument.BASS_GUITAR;
            case "cow_bell" -> Instrument.COW_BELL;
            default -> {
                try {
                    yield Instrument.valueOf(name.toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ex) {
                    yield Instrument.PIANO;
                }
            }
        };
    }

    private static Events.State note(MemorySegment e) {
        VWorld w = w(e, HybridEvents.NotePlayEvent.world);
        if (w == null || !Events.listens(NotePlayEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.NotePlayEvent.pos));
        int note = Math.clamp(e.get(JAVA_INT, HybridEvents.NotePlayEvent.note), 0, 24);
        var event = new NotePlayEvent(block, instrument(str(e, HybridEvents.NotePlayEvent.instrument)), new Note(note));
        return EventStates.Fire.of(
                e,
                event,
                () -> e.set(
                        JAVA_INT, HybridEvents.NotePlayEvent.note, event.getNote().getId()));
    }

    private static Events.State bell(MemorySegment e) {
        VWorld w = w(e, HybridEvents.BellRingEvent.world);
        if (w == null || !EventStates.listens(BellRingEvent.class, io.papermc.paper.event.block.BellRingEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.BellRingEvent.pos));
        BlockFace face = WorldEvents.face(e.get(JAVA_INT, HybridEvents.BellRingEvent.face));
        Entity entity = WorldEvents.entity(w, uuid(e, HybridEvents.BellRingEvent.entity), null);
        List<Event> events = new ArrayList<>();
        if (Events.listens(io.papermc.paper.event.block.BellRingEvent.class)) {
            events.add(new io.papermc.paper.event.block.BellRingEvent(block, face, entity));
        }
        if (Events.listens(BellRingEvent.class)) {
            events.add(new BellRingEvent(block, face, entity));
        }
        return new EventStates.Fire(e, events, null);
    }

    private static Events.State resonate(MemorySegment e) {
        VWorld w = w(e, HybridEvents.BellResonateEvent.world);
        if (w == null || !EventStates.listens(BellResonateEvent.class, BellRevealRaiderEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.BellResonateEvent.pos));
        int n = WorldEvents.count(e, HybridEvents.BellResonateEvent.raiders);
        MemorySegment ids = WorldEvents.items(e, HybridEvents.BellResonateEvent.raiders, 16);
        List<UUID> uuids = new ArrayList<>(n);
        List<LivingEntity> raiders = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            UUID id = uuid(ids, i * 16L);
            uuids.add(id);
            if (WorldEvents.entity(w, id, null) instanceof LivingEntity l) {
                raiders.add(l);
            } else {
                raiders.add(null);
            }
        }
        var resonate = new BellResonateEvent(
                block, new ArrayList<>(raiders.stream().filter(r -> r != null).toList()));
        List<BellRevealRaiderEvent> reveals = new ArrayList<>();
        List<Event> events = new ArrayList<>();
        if (Events.listens(BellResonateEvent.class)) {
            events.add(resonate);
        }
        if (Events.listens(BellRevealRaiderEvent.class)) {
            for (LivingEntity r : raiders) {
                if (r instanceof Raider raider) {
                    BellRevealRaiderEvent reveal = new BellRevealRaiderEvent(block, raider);
                    reveals.add(reveal);
                    events.add(reveal);
                }
            }
        }
        MemorySegment mask = e.get(
                        java.lang.foreign.ValueLayout.ADDRESS,
                        HybridEvents.BellResonateEvent.reveal + org.openbukkit.abi.HybridCore.Items.ptr)
                .reinterpret(4L * n);
        return new EventStates.Fire(e, events, () -> {
            for (int i = 0; i < n; i++) {
                LivingEntity r = raiders.get(i);
                boolean keep = r == null || resonate.getResonatedEntities().contains(r);
                for (BellRevealRaiderEvent reveal : reveals) {
                    if (reveal.getEntity().equals(r) && reveal.isCancelled()) {
                        keep = false;
                    }
                }
                mask.setAtIndex(JAVA_INT, i, keep ? 1 : 0);
            }
        });
    }

    private static Events.State tnt(MemorySegment e) {
        VWorld w = w(e, HybridEvents.TntPrimeEvent.world);
        if (w == null
                || !EventStates.listens(TNTPrimeEvent.class, com.destroystokyo.paper.event.block.TNTPrimeEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.TntPrimeEvent.pos));
        Entity entity = WorldEvents.entity(w, uuid(e, HybridEvents.TntPrimeEvent.entity), null);
        Block source = e.get(JAVA_INT, HybridEvents.TntPrimeEvent.has_source) != 0
                ? block(w, pos(e, HybridEvents.TntPrimeEvent.source))
                : null;
        int cause = e.get(JAVA_INT, HybridEvents.TntPrimeEvent.cause);
        TNTPrimeEvent.PrimeCause primeCause = switch (cause) {
            case HybridEvents.tnt_cause.REDSTONE -> TNTPrimeEvent.PrimeCause.REDSTONE;
            case HybridEvents.tnt_cause.PLAYER -> TNTPrimeEvent.PrimeCause.PLAYER;
            case HybridEvents.tnt_cause.EXPLOSION -> TNTPrimeEvent.PrimeCause.EXPLOSION;
            case HybridEvents.tnt_cause.PROJECTILE -> TNTPrimeEvent.PrimeCause.PROJECTILE;
            case HybridEvents.tnt_cause.BLOCK_BREAK -> TNTPrimeEvent.PrimeCause.BLOCK_BREAK;
            case HybridEvents.tnt_cause.DISPENSER -> TNTPrimeEvent.PrimeCause.DISPENSER;
            default -> TNTPrimeEvent.PrimeCause.FIRE;
        };
        List<Event> events = new ArrayList<>();
        if (Events.listens(TNTPrimeEvent.class)) {
            events.add(new TNTPrimeEvent(block, primeCause, entity, source));
        }
        if (Events.listens(com.destroystokyo.paper.event.block.TNTPrimeEvent.class)) {
            var reason = switch (cause) {
                case HybridEvents.tnt_cause.REDSTONE ->
                    com.destroystokyo.paper.event.block.TNTPrimeEvent.PrimeReason.REDSTONE;
                case HybridEvents.tnt_cause.EXPLOSION ->
                    com.destroystokyo.paper.event.block.TNTPrimeEvent.PrimeReason.EXPLOSION;
                case HybridEvents.tnt_cause.PROJECTILE ->
                    com.destroystokyo.paper.event.block.TNTPrimeEvent.PrimeReason.PROJECTILE;
                case HybridEvents.tnt_cause.PLAYER -> com.destroystokyo.paper.event.block.TNTPrimeEvent.PrimeReason.ITEM;
                default -> com.destroystokyo.paper.event.block.TNTPrimeEvent.PrimeReason.FIRE;
            };
            events.add(new com.destroystokyo.paper.event.block.TNTPrimeEvent(block, reason, entity));
        }
        return new EventStates.Fire(e, events, null);
    }

    private static Events.State sponge(MemorySegment e) {
        VWorld w = w(e, HybridEvents.SpongeAbsorbEvent.world);
        if (w == null || !Events.listens(SpongeAbsorbEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.SpongeAbsorbEvent.pos));
        List<Block> blocks = WorldEvents.blocks(w, e, HybridEvents.SpongeAbsorbEvent.blocks);
        List<BlockState> states = new ArrayList<>(blocks.size());
        for (Block b : blocks) {
            // The water is gone afterwards: each state is the block as it will be (air).
            states.add(VBlockState.create(w, b.getX(), b.getY(), b.getZ(), 0));
        }
        var event = new SpongeAbsorbEvent(block, states);
        int n = blocks.size();
        MemorySegment mask = e.get(
                        java.lang.foreign.ValueLayout.ADDRESS,
                        HybridEvents.SpongeAbsorbEvent.keep + org.openbukkit.abi.HybridCore.Items.ptr)
                .reinterpret(4L * n);
        return EventStates.Fire.of(e, event, () -> {
            for (int i = 0; i < n; i++) {
                Block b = blocks.get(i);
                boolean keep = event.getBlocks().stream()
                        .anyMatch(s -> s.getX() == b.getX() && s.getY() == b.getY() && s.getZ() == b.getZ());
                mask.setAtIndex(JAVA_INT, i, keep ? 1 : 0);
            }
        });
    }

    private static Events.State change(int kind, MemorySegment e) {
        Class<? extends Event> type = switch (kind) {
            case HybridEvents.event.MOISTURE_CHANGE -> MoistureChangeEvent.class;
            case HybridEvents.event.FLUID_LEVEL_CHANGE -> FluidLevelChangeEvent.class;
            default -> DragonEggFormEvent.class;
        };
        VWorld w = w(e, HybridEvents.BlockChangeEvent.world);
        if (w == null || !Events.listens(type)) {
            return null;
        }
        int[] p = pos(e, HybridEvents.BlockChangeEvent.pos);
        Block block = block(w, p);
        int next = e.get(JAVA_INT, HybridEvents.BlockChangeEvent.new_state);
        BlockState state = VBlockState.create(w, p[0], p[1], p[2], next);
        Event event = switch (kind) {
            case HybridEvents.event.MOISTURE_CHANGE -> new MoistureChangeEvent(block, state);
            case HybridEvents.event.FLUID_LEVEL_CHANGE -> new FluidLevelChangeEvent(block, VBlockData.of(next));
            default -> new DragonEggFormEvent(block, state, null);
        };
        return EventStates.Fire.of(e, event);
    }

    private static Events.State cauldron(MemorySegment e) {
        VWorld w = w(e, HybridEvents.CauldronEvent.world);
        if (w == null || !Events.listens(CauldronLevelChangeEvent.class)) {
            return null;
        }
        int[] p = pos(e, HybridEvents.CauldronEvent.pos);
        Entity entity = WorldEvents.entity(w, uuid(e, HybridEvents.CauldronEvent.entity), null);
        var reason = switch (e.get(JAVA_INT, HybridEvents.CauldronEvent.reason)) {
            case HybridEvents.cauldron_reason.BUCKET_FILL -> CauldronLevelChangeEvent.ChangeReason.BUCKET_FILL;
            case HybridEvents.cauldron_reason.BUCKET_EMPTY -> CauldronLevelChangeEvent.ChangeReason.BUCKET_EMPTY;
            case HybridEvents.cauldron_reason.BOTTLE_FILL -> CauldronLevelChangeEvent.ChangeReason.BOTTLE_FILL;
            case HybridEvents.cauldron_reason.BOTTLE_EMPTY -> CauldronLevelChangeEvent.ChangeReason.BOTTLE_EMPTY;
            case HybridEvents.cauldron_reason.BANNER_WASH -> CauldronLevelChangeEvent.ChangeReason.BANNER_WASH;
            case HybridEvents.cauldron_reason.ARMOR_WASH -> CauldronLevelChangeEvent.ChangeReason.ARMOR_WASH;
            case HybridEvents.cauldron_reason.SHULKER_WASH -> CauldronLevelChangeEvent.ChangeReason.SHULKER_WASH;
            case HybridEvents.cauldron_reason.EXTINGUISH -> CauldronLevelChangeEvent.ChangeReason.EXTINGUISH;
            case HybridEvents.cauldron_reason.EVAPORATE -> CauldronLevelChangeEvent.ChangeReason.EVAPORATE;
            case HybridEvents.cauldron_reason.NATURAL_FILL -> CauldronLevelChangeEvent.ChangeReason.NATURAL_FILL;
            default -> CauldronLevelChangeEvent.ChangeReason.UNKNOWN;
        };
        BlockState next = VBlockState.create(w, p[0], p[1], p[2], e.get(JAVA_INT, HybridEvents.CauldronEvent.new_state));
        return EventStates.Fire.of(e, new CauldronLevelChangeEvent(block(w, p), entity, reason, next));
    }

    private static Events.State physics(MemorySegment e) {
        VWorld w = w(e, HybridEvents.PhysicsEvent.world);
        if (w == null || !Events.listens(BlockPhysicsEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.PhysicsEvent.pos));
        Block source = block(w, pos(e, HybridEvents.PhysicsEvent.source));
        var data = VBlockData.of(e.get(JAVA_INT, HybridEvents.PhysicsEvent.source_state));
        return EventStates.Fire.of(e, new BlockPhysicsEvent(block, data, source));
    }

    /** A single {@code PhysicsEvent} record per event depth, for the entries of a batch. */
    private static MemorySegment[] physicsRecords = new MemorySegment[0];

    /**
     * The entries of a {@code PhysicsBatchEvent} (events 1.29): each fires its
     * {@link BlockPhysicsEvent} through all stages, in order, as its single event would, and
     * gets its outcome written back.
     */
    static void physicsBatch(MemorySegment header) {
        MemorySegment b = header.reinterpret(HybridEvents.PhysicsBatchEvent.SIZE);
        long count = b.get(JAVA_LONG, HybridEvents.PhysicsBatchEvent.entries + HybridCore.Items.len);
        if (count <= 0
                || w(b, HybridEvents.PhysicsBatchEvent.world) == null
                || !Events.listens(BlockPhysicsEvent.class)) {
            return;
        }
        MemorySegment entries = b.get(
                        java.lang.foreign.ValueLayout.ADDRESS,
                        HybridEvents.PhysicsBatchEvent.entries + HybridCore.Items.ptr)
                .reinterpret(count * HybridEvents.PhysicsEntry.SIZE);
        MemorySegment rec = physicsRecord();
        rec.fill((byte) 0);
        rec.set(JAVA_INT, HybridCore.EventHeader.size, (int) HybridEvents.PhysicsEvent.SIZE);
        rec.set(JAVA_INT, HybridCore.EventHeader.kind, HybridEvents.event.BLOCK_PHYSICS);
        MemorySegment.copy(
                b, HybridEvents.PhysicsBatchEvent.world, rec, HybridEvents.PhysicsEvent.world, HybridCore.WorldHandle.SIZE);
        rec.set(
                JAVA_INT,
                HybridEvents.PhysicsEvent.source_state,
                b.get(JAVA_INT, HybridEvents.PhysicsBatchEvent.source_state));
        for (long entryIndex = 0; entryIndex < count; entryIndex++) {
            MemorySegment entry =
                    entries.asSlice(entryIndex * HybridEvents.PhysicsEntry.SIZE, HybridEvents.PhysicsEntry.SIZE);
            rec.set(JAVA_INT, HybridCore.EventHeader.cancelled, 0);
            MemorySegment.copy(
                    entry, HybridEvents.PhysicsEntry.pos, rec, HybridEvents.PhysicsEvent.pos, HybridCore.BlockPos.SIZE);
            rec.set(JAVA_INT, HybridEvents.PhysicsEvent.state, entry.get(JAVA_INT, HybridEvents.PhysicsEntry.state));
            MemorySegment.copy(
                    entry, HybridEvents.PhysicsEntry.source, rec, HybridEvents.PhysicsEvent.source, HybridCore.BlockPos.SIZE);
            Native.epoch++;
            Events.State state = physics(rec);
            if (state != null) {
                state.allStages();
                entry.set(JAVA_INT, HybridEvents.PhysicsEntry.cancelled, state.cancelled() ? 1 : 0);
            }
        }
    }

    /** The record of this event depth (a listener's own block change may fire a nested batch). */
    private static MemorySegment physicsRecord() {
        int depth = Events.depth;
        if (depth >= physicsRecords.length) {
            physicsRecords = java.util.Arrays.copyOf(physicsRecords, depth + 4);
        }
        MemorySegment rec = physicsRecords[depth];
        if (rec == null) {
            rec = java.lang.foreign.Arena.global().allocate(HybridEvents.PhysicsEvent.LAYOUT);
            physicsRecords[depth] = rec;
        }
        return rec;
    }

    private static Events.State damage(int kind, MemorySegment e) {
        boolean abort = kind == HybridEvents.event.BLOCK_DAMAGE_ABORT;
        VWorld w = w(e, HybridEvents.BlockDamageEvent.world);
        Player player = Layer.server.players.get(uuid(e, HybridEvents.BlockDamageEvent.player));
        if (w == null
                || player == null
                || !Events.listens(abort ? BlockDamageAbortEvent.class : BlockDamageEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.BlockDamageEvent.pos));
        ItemStack item = WorldEvents.stack(e, HybridEvents.BlockDamageEvent.item);
        if (abort) {
            return EventStates.Fire.of(e, new BlockDamageAbortEvent(player, block, item));
        }
        var event = new BlockDamageEvent(
                player,
                block,
                WorldEvents.face(e.get(JAVA_INT, HybridEvents.BlockDamageEvent.face)),
                item,
                e.get(JAVA_INT, HybridEvents.BlockDamageEvent.insta_break) != 0);
        return EventStates.Fire.of(
                e,
                event,
                () -> e.set(JAVA_INT, HybridEvents.BlockDamageEvent.insta_break, event.getInstaBreak() ? 1 : 0));
    }

    private static Events.State canBuild(MemorySegment e) {
        VWorld w = w(e, HybridEvents.CanBuildEvent.world);
        if (w == null || !Events.listens(BlockCanBuildEvent.class)) {
            return null;
        }
        Player player = Layer.server.players.get(uuid(e, HybridEvents.CanBuildEvent.player));
        Block block = block(w, pos(e, HybridEvents.CanBuildEvent.pos));
        EquipmentSlot hand =
                e.get(JAVA_INT, HybridEvents.CanBuildEvent.hand) == 0 ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        var event = new BlockCanBuildEvent(
                block,
                player,
                VBlockData.of(e.get(JAVA_INT, HybridEvents.CanBuildEvent.state)),
                e.get(JAVA_INT, HybridEvents.CanBuildEvent.buildable) != 0,
                hand);
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.CanBuildEvent.buildable, event.isBuildable() ? 1 : 0));
    }

    private static Events.State dispenseEntity(int kind, MemorySegment e) {
        boolean armor = kind == HybridEvents.event.BLOCK_DISPENSE_ARMOR;
        VWorld w = w(e, HybridEvents.DispenseEntityEvent.world);
        if (w == null || !Events.listens(armor ? BlockDispenseArmorEvent.class : BlockShearEntityEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.DispenseEntityEvent.pos));
        ItemStack item = WorldEvents.stack(e, HybridEvents.DispenseEntityEvent.item);
        Entity entity = WorldEvents.entity(w, uuid(e, HybridEvents.DispenseEntityEvent.entity), null);
        if (armor) {
            return entity instanceof LivingEntity l
                    ? EventStates.Fire.of(e, new BlockDispenseArmorEvent(block, item, l))
                    : null;
        }
        return entity == null
                ? null
                : EventStates.Fire.of(
                        e,
                        new BlockShearEntityEvent(
                                block, entity, item, WorldEvents.stacks(e, HybridEvents.DispenseEntityEvent.drops)));
    }

    private static Events.State dispenseLoot(MemorySegment e) {
        VWorld w = w(e, HybridEvents.LootEvent.world);
        if (w == null || !Events.listens(BlockDispenseLootEvent.class)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.LootEvent.pos));
        Player player = Layer.server.players.get(uuid(e, HybridEvents.LootEvent.player));
        List<ItemStack> loot = WorldEvents.stacks(e, HybridEvents.LootEvent.drops);
        List<ItemStack> before = copy(loot);
        var event = new BlockDispenseLootEvent(player, block, loot, lootTable(str(e, HybridEvents.LootEvent.loot_table)));
        return EventStates.Fire.of(e, event, () -> {
            if (!event.getDispensedLoot().equals(before)) {
                WorldEvents.setStacks(
                        e.get(java.lang.foreign.ValueLayout.ADDRESS, HybridEvents.LootEvent.drops_out),
                        event.getDispensedLoot());
            }
        });
    }

    static List<ItemStack> copy(List<ItemStack> stacks) {
        List<ItemStack> out = new ArrayList<>(stacks.size());
        for (ItemStack s : stacks) {
            out.add(s == null ? null : s.clone());
        }
        return out;
    }

    static org.bukkit.loot.LootTable lootTable(String key) {
        NamespacedKey k = key.isEmpty() ? null : NamespacedKey.fromString(key);
        return k == null ? null : Layer.server.getLootTable(k);
    }

    static GameEvent gameEvent(MemorySegment e, long offset) {
        NamespacedKey key = NamespacedKey.fromString(WorldEvents.key(e, offset));
        return key == null ? null : Registry.GAME_EVENT.get(key);
    }

    private static Events.State entityForm(MemorySegment e) {
        VWorld w = w(e, HybridEvents.EntityBlockFormEvent.world);
        if (w == null || !Events.listens(EntityBlockFormEvent.class)) {
            return null;
        }
        int[] p = pos(e, HybridEvents.EntityBlockFormEvent.pos);
        Entity entity = WorldEvents.entity(w, uuid(e, HybridEvents.EntityBlockFormEvent.entity), null);
        if (entity == null) {
            return null;
        }
        BlockState next =
                VBlockState.create(w, p[0], p[1], p[2], e.get(JAVA_INT, HybridEvents.EntityBlockFormEvent.new_state));
        return EventStates.Fire.of(e, new EntityBlockFormEvent(entity, block(w, p), next));
    }

    private static Events.State bloom(MemorySegment e) {
        VWorld w = w(e, HybridEvents.SculkBloomEvent.world);
        if (w == null || !Events.listens(SculkBloomEvent.class)) {
            return null;
        }
        var event = new SculkBloomEvent(
                block(w, pos(e, HybridEvents.SculkBloomEvent.pos)), e.get(JAVA_INT, HybridEvents.SculkBloomEvent.charge));
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.SculkBloomEvent.charge, event.getCharge()));
    }

    private static Events.State vaultItem(MemorySegment e) {
        VWorld w = w(e, HybridEvents.BlockItemEvent.world);
        if (w == null || !Events.listens(VaultDisplayItemEvent.class)) {
            return null;
        }
        ItemStack item = WorldEvents.stack(e, HybridEvents.BlockItemEvent.item);
        ItemStack[] written = {item == null ? null : item.clone()};
        var event = new VaultDisplayItemEvent(block(w, pos(e, HybridEvents.BlockItemEvent.pos)), item);
        return EventStates.Fire.of(e, event, () -> {
            ItemStack now = event.getDisplayItem();
            if (now != null && !now.equals(written[0])) {
                written[0] = now.clone();
                e.set(JAVA_LONG, HybridEvents.BlockItemEvent.item, Api.stack(VItemStack.snbt(now)));
            }
        });
    }

    private static Vault.State vault(int state) {
        String text = NativeAccess.stateName(state);
        int i = text == null ? -1 : text.indexOf("vault_state=");
        if (i < 0) {
            return Vault.State.INACTIVE;
        }
        String v = text.substring(i + "vault_state=".length()).split("[,\\]]")[0];
        try {
            return Vault.State.valueOf(v.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return Vault.State.INACTIVE;
        }
    }

    private static Events.State vaultState(MemorySegment e) {
        VWorld w = w(e, HybridEvents.PlayerBlockChangeEvent.world);
        if (w == null || !Events.listens(VaultChangeStateEvent.class)) {
            return null;
        }
        Player player = Layer.server.players.get(uuid(e, HybridEvents.PlayerBlockChangeEvent.player));
        Block block = block(w, pos(e, HybridEvents.PlayerBlockChangeEvent.pos));
        return EventStates.Fire.of(
                e,
                new VaultChangeStateEvent(
                        block,
                        player,
                        vault(e.get(JAVA_INT, HybridEvents.PlayerBlockChangeEvent.old_state)),
                        vault(e.get(JAVA_INT, HybridEvents.PlayerBlockChangeEvent.new_state))));
    }

    private static Events.State plain(int kind, MemorySegment e) {
        Class<? extends Event> type = switch (kind) {
            case HybridEvents.event.BEACON_ACTIVATE -> BeaconActivatedEvent.class;
            case HybridEvents.event.BEACON_DEACTIVATE -> BeaconDeactivatedEvent.class;
            default -> BlockFailedDispenseEvent.class;
        };
        VWorld w = w(e, HybridEvents.PlayerBlockEvent.world);
        if (w == null || !Events.listens(type)) {
            return null;
        }
        Block block = block(w, pos(e, HybridEvents.PlayerBlockEvent.pos));
        Event event = switch (kind) {
            case HybridEvents.event.BEACON_ACTIVATE -> new BeaconActivatedEvent(block);
            case HybridEvents.event.BEACON_DEACTIVATE -> new BeaconDeactivatedEvent(block);
            default -> new BlockFailedDispenseEvent(block);
        };
        return EventStates.Fire.of(e, event);
    }

    private static Events.State beacon(MemorySegment e) {
        VWorld w = w(e, HybridEvents.BeaconApplyEvent.world);
        Player player = Layer.server.players.get(uuid(e, HybridEvents.BeaconApplyEvent.player));
        if (w == null || player == null || !Events.listens(BeaconEffectEvent.class)) {
            return null;
        }
        NamespacedKey key = NamespacedKey.fromString(WorldEvents.key(e, HybridEvents.BeaconApplyEvent.effect));
        PotionEffectType type = key == null ? null : Registry.MOB_EFFECT.get(key);
        if (type == null) {
            return null;
        }
        var effect = new PotionEffect(
                type,
                e.get(JAVA_INT, HybridEvents.BeaconApplyEvent.duration),
                e.get(JAVA_INT, HybridEvents.BeaconApplyEvent.amplifier),
                true,
                true);
        var event = new BeaconEffectEvent(
                block(w, pos(e, HybridEvents.BeaconApplyEvent.pos)),
                effect,
                player,
                e.get(JAVA_INT, HybridEvents.BeaconApplyEvent.primary) != 0);
        return EventStates.Fire.of(e, event, () -> {
            PotionEffect now = event.getEffect();
            if (now != null) {
                e.set(JAVA_INT, HybridEvents.BeaconApplyEvent.amplifier, now.getAmplifier());
                e.set(JAVA_INT, HybridEvents.BeaconApplyEvent.duration, now.getDuration());
            }
        });
    }
}
