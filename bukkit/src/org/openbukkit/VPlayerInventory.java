// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.lang.invoke.MethodHandle;
import java.util.List;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/**
 * A player's inventory in Bukkit's slot order (0–8 hotbar, 9–35 main, 36–39 boots to helmet, 40
 * off hand, 41 body, 42 saddle: Vanilla's {@code Inventory.EQUIPMENT_SLOT_MAPPING}); every slot
 * is read from and written to the server ({@code /item} slot names).
 */
public abstract class VPlayerInventory extends VHumanInventory {
    private static final MethodHandle NEW = Impl.constructor(VPlayerInventory.class, VPlayer.class);
    private static final String[] SLOTS = new String[43];

    static {
        for (int i = 0; i < 36; i++) {
            SLOTS[i] = "container." + i;
        }
        System.arraycopy(EQUIPMENT, 0, SLOTS, 36, EQUIPMENT.length);
    }

    private final VPlayer player;
    private final VItemStack[] cachedSlots = new VItemStack[SLOTS.length];
    private volatile int cachedHeldSlot;

    protected VPlayerInventory(VPlayer player) {
        this.player = player;
    }

    static PlayerInventory create(VPlayer player) {
        try {
            return (VPlayerInventory) NEW.invokeExact(player);
        } catch (Throwable t) {
            throw Native.rethrow(t);
        }
    }

    private static String name(int index) {
        return index == MAIN_HAND ? "weapon.mainhand" : SLOTS[index];
    }

    private VItemStack cached(int slotIndex) {
        if (slotIndex < 0 || slotIndex >= cachedSlots.length) {
            return null;
        }
        VItemStack stack = cachedSlots[slotIndex];
        return stack == null ? null : stack.clone();
    }

    /** Captures live slots and held slot before the player disconnects. */
    void captureInventory() {
        var snap = player.readLiveSnapshot();
        if (snap != null && snap.heldSlot() >= 0 && snap.heldSlot() <= 8) {
            cachedHeldSlot = snap.heldSlot();
        }
        if (!Ctx.mine() || player.isSessionInactive()) {
            return;
        }
        Native.scratch();
        int[] heldStatus = new int[1];
        double held = Api.prop(player.getUniqueId(), HybridEntities.prop.PLAYER_SELECTED_SLOT, heldStatus);
        if (heldStatus[0] == HybridCore.status.OK) {
            cachedHeldSlot = Math.clamp((int) held, 0, 8);
        }
        String[] snbt = new String[1];
        for (int i = 0; i < SLOTS.length; i++) {
            int status = EntityApi.slot(player.getUniqueId(), SLOTS[i], snbt);
            if (status == HybridCore.status.OK) {
                VItemStack v = VItemStack.fromSnbt(snbt[0]);
                cachedSlots[i] = v.isEmpty() ? null : v.clone();
            }
        }
    }

    /** The stack in a slot as a mirror of it ({@link #MAIN_HAND}: the selected one), null when empty. */
    private VItemStack read(int index) {
        int cacheIndex = index;
        if (cacheIndex == MAIN_HAND) {
            if (!player.isSessionInactive()) {
                var snap = player.readLiveSnapshot();
                if (snap != null && snap.heldSlot() >= 0 && snap.heldSlot() <= 8) {
                    cachedHeldSlot = snap.heldSlot();
                }
            }
            cacheIndex = cachedHeldSlot;
        }
        if (player.isSessionInactive() || (!player.isOnline() && player.everJoined)) {
            return cached(cacheIndex);
        }
        if (Ctx.asyncTask()) {
            int id = player.worldId();
            final int slot = cacheIndex;
            try {
                return Layer.server.scheduler.onWorldAndWait(id, () -> {
                    if (player.isSessionInactive() || (!player.isOnline() && player.everJoined)) {
                        return cached(slot);
                    }
                    return read(index);
                });
            } catch (IllegalStateException e) {
                if (player.isSessionInactive()
                        || (!player.isOnline() && player.everJoined)
                        || e.getCause() instanceof java.util.concurrent.TimeoutException) {
                    return cached(slot);
                }
                throw e;
            }
        }
        if (!Ctx.mine()) {
            return cached(cacheIndex);
        }
        player.requireSession();
        String slot = name(index);
        String[] snbt = new String[1];
        int status = EntityApi.slot(player.getUniqueId(), slot, snbt);
        if (status != HybridCore.status.OK
                && (player.leaving || player.disconnected || (player.everJoined && status == HybridCore.status.NOT_FOUND))) {
            return cached(cacheIndex);
        }
        MenuStates.checkInventory(status, "PlayerInventory.getItem");
        VItemStack v = VItemStack.fromSnbt(snbt[0]);
        if (cacheIndex >= 0 && cacheIndex < cachedSlots.length) {
            cachedSlots[cacheIndex] = v.isEmpty() ? null : v.clone();
        }
        return v.isEmpty() ? null : v.mirror(this, index);
    }

    @Override
    VItemStack slot(int index) {
        // as Vanilla's inventory: a slot past its end is empty
        return index >= SLOTS.length && index != MAIN_HAND ? null : read(index);
    }

    @Override
    public ItemStack[] getContents() {
        if (player.isSessionInactive() || (!player.isOnline() && player.everJoined)) {
            return super.getContents();
        }
        return Ctx.asyncTask() ? player.live(super::getContents) : super.getContents();
    }

    @Override
    void put(int index, VItemStack stack) {
        if (index >= SLOTS.length && index != MAIN_HAND) {
            // as Paper: reading past the end is empty, writing fails
            throw new ArrayIndexOutOfBoundsException(index);
        }
        int cacheIndex = index == MAIN_HAND ? cachedHeldSlot : index;
        if (cacheIndex >= 0 && cacheIndex < cachedSlots.length) {
            cachedSlots[cacheIndex] = stack == null || stack.isEmpty() ? null : stack.clone();
        }
        if (player.isSessionInactive() || (!player.isOnline() && player.everJoined)) {
            return;
        }
        if (!Ctx.mine()) {
            player.change(() -> put(index, stack));
            return;
        }
        player.requireSession();
        int status = EntityApi.setSlot(player.getUniqueId(), name(index), VItemStack.snbt(stack));
        if (status == HybridCore.status.NOT_FOUND && (player.leaving || player.disconnected || player.everJoined)) {
            return;
        }
        MenuStates.checkInventory(status, "PlayerInventory.setItem");
    }

    @Override
    public Player getHolder() {
        return player;
    }

    @Override
    public org.bukkit.inventory.InventoryHolder getHolder(boolean useSnapshot) {
        return player;
    }

    @Override
    public List<HumanEntity> getViewers() {
        List<HumanEntity> viewers = new java.util.ArrayList<>();
        viewers.add(player);
        for (VPlayer p : Layer.server.players.values())
            if (p != player && p.openView != null && p.openView.top == this) viewers.add(p);
        return viewers;
    }

    @Override
    public int getHeldItemSlot() {
        if (player.isSessionInactive()) {
            return cachedHeldSlot;
        }
        if (!Ctx.mine()) {
            var snap = player.readLiveSnapshot();
            if (snap != null) {
                cachedHeldSlot = Math.clamp(snap.heldSlot(), 0, 8);
                return cachedHeldSlot;
            }
            return cachedHeldSlot;
        }
        player.requireSession();
        Native.scratch();
        int[] status = new int[1];
        double slot = Api.prop(player.getUniqueId(), HybridEntities.prop.PLAYER_SELECTED_SLOT, status);
        if (status[0] == HybridCore.status.NOT_FOUND && (player.leaving || player.disconnected || player.everJoined)) {
            return cachedHeldSlot;
        }
        MenuStates.checkInventory(status[0], "PlayerInventory.getHeldItemSlot");
        cachedHeldSlot = Math.clamp((int) slot, 0, 8);
        return cachedHeldSlot;
    }

    @Override
    public void setHeldItemSlot(int slot) {
        if (slot < 0 || slot > 8) {
            throw new IllegalArgumentException("Slot is not between 0 and 8 inclusive");
        }
        cachedHeldSlot = slot;
        if (player.isSessionInactive() || (!player.isOnline() && player.everJoined)) {
            return;
        }
        if (!Ctx.mine()) {
            player.change(() -> setHeldItemSlot(slot));
            return;
        }
        player.requireSession();
        Native.scratch();
        int status = Api.setProp(player.getUniqueId(), HybridEntities.prop.PLAYER_SELECTED_SLOT, slot);
        if (status == HybridCore.status.NOT_FOUND && (player.leaving || player.disconnected || player.everJoined)) {
            return;
        }
        MenuStates.checkInventory(status, "PlayerInventory.setHeldItemSlot");
    }
}
