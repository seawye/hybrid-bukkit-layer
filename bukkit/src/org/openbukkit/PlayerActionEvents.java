// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.openbukkit.Events.uuid;

import com.destroystokyo.paper.event.player.PlayerAdvancementCriterionGrantEvent;
import com.destroystokyo.paper.event.player.PlayerRecipeBookClickEvent;
import io.papermc.paper.event.player.PlayerPickBlockEvent;
import io.papermc.paper.event.player.PlayerPickEntityEvent;
import io.papermc.paper.event.player.PlayerPickItemEvent;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import java.util.UUID;
import org.bukkit.GameEvent;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.block.Block;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Egg;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.event.Event;
import org.bukkit.event.block.BlockReceiveGameEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerEggThrowEvent;
import org.bukkit.event.player.PlayerLocaleChangeEvent;
import org.bukkit.event.player.PlayerPickupArrowEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridEvents;

/**
 * Native player actions and block reactions → Bukkit events: buckets, the client's language,
 * thrown eggs, picked up arrows, picked blocks and entities, recipe book clicks, advancement criteria
 * and game events reaching sculk blocks.
 */
final class PlayerActionEvents {
    private PlayerActionEvents() {}

    static void kinds(Map<Class<? extends Event>, Integer> m) {
        m.put(PlayerBucketEmptyEvent.class, HybridEvents.event.PLAYER_BUCKET);
        m.put(PlayerBucketFillEvent.class, HybridEvents.event.PLAYER_BUCKET);
        m.put(PlayerLocaleChangeEvent.class, HybridEvents.event.PLAYER_LOCALE_CHANGE);
        m.put(PlayerEggThrowEvent.class, HybridEvents.event.PLAYER_EGG_THROW);
        m.put(PlayerPickupArrowEvent.class, HybridEvents.event.PLAYER_PICKUP_ARROW);
        m.put(PlayerPickItemEvent.class, HybridEvents.event.PLAYER_PICK_BLOCK);
        m.put(PlayerPickBlockEvent.class, HybridEvents.event.PLAYER_PICK_BLOCK);
        m.put(PlayerPickEntityEvent.class, HybridEvents.event.PLAYER_PICK_ENTITY);
        m.put(PlayerRecipeBookClickEvent.class, HybridEvents.event.PLAYER_RECIPE_BOOK_CLICK);
        m.put(PlayerAdvancementCriterionGrantEvent.class, HybridEvents.event.PLAYER_ADVANCEMENT_CRITERION);
        m.put(BlockReceiveGameEvent.class, HybridEvents.event.BLOCK_RECEIVE_GAME_EVENT);
    }

    static Events.State create(int kind, MemorySegment h) {
        return switch (kind) {
            case HybridEvents.event.PLAYER_BUCKET -> bucket(h.reinterpret(HybridEvents.BucketEvent.SIZE));
            case HybridEvents.event.PLAYER_LOCALE_CHANGE -> locale(h.reinterpret(HybridEvents.LocaleChangeEvent.SIZE));
            case HybridEvents.event.PLAYER_EGG_THROW -> egg(h.reinterpret(HybridEvents.EggThrowEvent.SIZE));
            case HybridEvents.event.PLAYER_PICKUP_ARROW -> arrow(h.reinterpret(HybridEvents.PickupArrowEvent.SIZE));
            case HybridEvents.event.PLAYER_PICK_BLOCK, HybridEvents.event.PLAYER_PICK_ENTITY ->
                pick(kind, h.reinterpret(HybridEvents.PickItemEvent.SIZE));
            case HybridEvents.event.PLAYER_RECIPE_BOOK_CLICK ->
                recipe(h.reinterpret(HybridEvents.RecipeBookClickEvent.SIZE));
            case HybridEvents.event.PLAYER_ADVANCEMENT_CRITERION ->
                criterion(h.reinterpret(HybridEvents.AdvancementCriterionEvent.SIZE));
            case HybridEvents.event.BLOCK_RECEIVE_GAME_EVENT -> gameEvent(h.reinterpret(HybridEvents.BlockGameEvent.SIZE));
            default -> null;
        };
    }

    private static VPlayer player(MemorySegment e, long offset) {
        return Layer.server.players.get(uuid(e, offset));
    }

    private static Events.State bucket(MemorySegment e) {
        boolean empty = e.get(JAVA_INT, HybridEvents.BucketEvent.action) == HybridEvents.bucket_action.EMPTY;
        VWorld w = Events.world(e, HybridEvents.BucketEvent.world);
        VPlayer p = player(e, HybridEvents.BucketEvent.player);
        if (w == null
                || p == null
                || !Events.listens(empty ? PlayerBucketEmptyEvent.class : PlayerBucketFillEvent.class)) {
            return null;
        }
        Block block = WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.BucketEvent.pos));
        Block clicked = WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.BucketEvent.clicked));
        ItemStack bucket = WorldEvents.stack(e, HybridEvents.BucketEvent.bucket);
        ItemStack result = WorldEvents.stack(e, HybridEvents.BucketEvent.result);
        EquipmentSlot hand = e.get(JAVA_INT, HybridEvents.BucketEvent.hand) == HybridCore.hand.OFF
                ? EquipmentSlot.OFF_HAND
                : EquipmentSlot.HAND;
        var face = WorldEvents.face(e.get(JAVA_INT, HybridEvents.BucketEvent.face));
        PlayerBucketEvent event = empty
                ? new PlayerBucketEmptyEvent(p, block, clicked, face, bucket.getType(), result, hand)
                : new PlayerBucketFillEvent(p, block, clicked, face, bucket.getType(), result, hand);
        ItemStack[] written = {result.clone()};
        return EventStates.Fire.of(e, event, () -> {
            ItemStack now = event.getItemStack();
            if (now != null && !now.equals(written[0])) {
                written[0] = now.clone();
                e.set(
                        JAVA_LONG,
                        HybridEvents.BucketEvent.result,
                        now.isEmpty() ? HybridCore.item_stack.EMPTY : Api.stack(VItemStack.snbt(now)));
            }
        });
    }

    private static Events.State locale(MemorySegment e) {
        VPlayer p = player(e, HybridEvents.LocaleChangeEvent.player);
        if (p == null || !Events.listens(PlayerLocaleChangeEvent.class)) {
            return null;
        }
        return EventStates.Fire.of(
                e, new PlayerLocaleChangeEvent(p, Events.str(e, HybridEvents.LocaleChangeEvent.locale)));
    }

    private static Events.State egg(MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.EggThrowEvent.world);
        VPlayer p = player(e, HybridEvents.EggThrowEvent.player);
        if (w == null
                || p == null
                || !Events.listens(PlayerEggThrowEvent.class)
                || !(WorldEvents.entity(w, uuid(e, HybridEvents.EggThrowEvent.egg), "minecraft:egg")
                        instanceof Egg egg)) {
            return null;
        }
        EntityType type = VEntity.typeOf(WorldEvents.key(e, HybridEvents.EggThrowEvent.hatch_type));
        int hatches = e.get(JAVA_INT, HybridEvents.EggThrowEvent.hatches);
        var event = new PlayerEggThrowEvent(
                p,
                egg,
                e.get(JAVA_INT, HybridEvents.EggThrowEvent.hatching) != 0,
                (byte) Math.min(hatches, Byte.MAX_VALUE),
                type == null ? EntityType.CHICKEN : type);
        return EventStates.Fire.of(e, event, () -> {
            e.set(JAVA_INT, HybridEvents.EggThrowEvent.hatching, event.isHatching() ? 1 : 0);
            e.set(JAVA_INT, HybridEvents.EggThrowEvent.hatches, Math.max(0, event.getNumHatches()));
            e.set(
                    JAVA_INT,
                    HybridEvents.EggThrowEvent.hatch_type,
                    Api.key(event.getHatchingType().getKey().toString()));
        });
    }

    /**
     * An arrow or trident a player picks up. As on Paper, the event's item is an item entity of
     * the arrow's stack at its place that never joins the world. It shares the handler list of
     * {@code PlayerPickupItemEvent}, whose listeners get it too.
     */
    private static Events.State arrow(MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.PickupArrowEvent.world);
        VPlayer p = player(e, HybridEvents.PickupArrowEvent.player);
        if (w == null
                || p == null
                || !Events.listens(PlayerPickupArrowEvent.class)
                || !(WorldEvents.entity(w, uuid(e, HybridEvents.PickupArrowEvent.arrow), null)
                        instanceof AbstractArrow arrow)) {
            return null;
        }
        ItemStack stack = WorldEvents.stack(e, HybridEvents.PickupArrowEvent.item);
        return EventStates.Fire.of(
                e, new PlayerPickupArrowEvent(p, PaperEvents.droppedItem(w, arrow.getLocation(), stack), arrow));
    }

    /**
     * A player picks a block or an entity (middle click): Paper's {@code PlayerPickBlockEvent} or
     * {@code PlayerPickEntityEvent} with the slots the server would use; the slots a plugin sets
     * go back.
     */
    private static Events.State pick(int kind, MemorySegment e) {
        VPlayer p = player(e, HybridEvents.PickItemEvent.player);
        VWorld w = Events.world(e, HybridEvents.PickItemEvent.world);
        if (w == null && p != null && p.getWorld() instanceof VWorld own) {
            w = own;
        }
        if (p == null || w == null) {
            return null;
        }
        ItemStack stack = WorldEvents.stack(e, HybridEvents.PickItemEvent.item);
        boolean data = e.get(JAVA_INT, HybridEvents.PickItemEvent.include_data) != 0;
        int target = e.get(JAVA_INT, HybridEvents.PickItemEvent.target_slot);
        int source = e.get(JAVA_INT, HybridEvents.PickItemEvent.source_slot);
        PlayerPickItemEvent event;
        if (kind == HybridEvents.event.PLAYER_PICK_BLOCK) {
            if (!Events.listens(PlayerPickBlockEvent.class)) {
                return null;
            }
            Block block = WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.PickItemEvent.pos));
            event = new PlayerPickBlockEvent(p, block, stack, data, target, source);
        } else {
            Entity picked = WorldEvents.entity(w, uuid(e, HybridEvents.PickItemEvent.entity), null);
            if (picked == null || !Events.listens(PlayerPickEntityEvent.class)) {
                return null;
            }
            event = new PlayerPickEntityEvent(p, picked, stack, data, target, source);
        }
        return EventStates.Fire.of(e, event, () -> {
            e.set(JAVA_INT, HybridEvents.PickItemEvent.target_slot, event.getTargetSlot());
            e.set(JAVA_INT, HybridEvents.PickItemEvent.source_slot, event.getSourceSlot());
        });
    }

    private static Events.State recipe(MemorySegment e) {
        VPlayer p = player(e, HybridEvents.RecipeBookClickEvent.player);
        NamespacedKey key = NamespacedKey.fromString(Events.str(e, HybridEvents.RecipeBookClickEvent.recipe));
        if (p == null || key == null || !Events.listens(PlayerRecipeBookClickEvent.class)) {
            return null;
        }
        var event =
                new PlayerRecipeBookClickEvent(p, key, e.get(JAVA_INT, HybridEvents.RecipeBookClickEvent.make_all) != 0);
        // the recipe a plugin sets instead is not taken (the record has no room for it)
        return EventStates.Fire.of(
                e, event, () -> e.set(JAVA_INT, HybridEvents.RecipeBookClickEvent.make_all, event.isMakeAll() ? 1 : 0));
    }

    private static Events.State criterion(MemorySegment e) {
        VPlayer p = player(e, HybridEvents.AdvancementCriterionEvent.player);
        NamespacedKey key = NamespacedKey.fromString(Events.str(e, HybridEvents.AdvancementCriterionEvent.advancement));
        if (p == null || key == null || !Events.listens(PlayerAdvancementCriterionGrantEvent.class)) {
            return null;
        }
        var advancement = Layer.server.getAdvancement(key);
        if (advancement == null) {
            return null;
        }
        return EventStates.Fire.of(
                e,
                new PlayerAdvancementCriterionGrantEvent(
                        p, advancement, Events.str(e, HybridEvents.AdvancementCriterionEvent.criterion)));
    }

    private static Events.State gameEvent(MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.BlockGameEvent.world);
        if (w == null || !Events.listens(BlockReceiveGameEvent.class)) {
            return null;
        }
        NamespacedKey key = NamespacedKey.fromString(WorldEvents.key(e, HybridEvents.BlockGameEvent.event));
        GameEvent event = key == null ? null : Registry.GAME_EVENT.get(key);
        if (event == null) {
            return null;
        }
        UUID id = uuid(e, HybridEvents.BlockGameEvent.source);
        VPlayer p = Layer.server.players.get(id);
        Entity source = p != null ? p : id.equals(WorldEvents.NIL) ? null : WorldEvents.entity(w, id, null);
        return EventStates.Fire.of(
                e,
                new BlockReceiveGameEvent(
                        event, WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.BlockGameEvent.pos)), source));
    }
}
