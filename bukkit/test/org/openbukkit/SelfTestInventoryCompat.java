// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.util.List;
import org.bukkit.Material;
import org.bukkit.entity.HumanEntity;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

/** Storage searches must not consume equipment or other non-storage slots. */
public final class SelfTestInventoryCompat {
    private SelfTestInventoryCompat() {}

    private static final class Slots extends VInventory {
        private final VItemStack[] items = new VItemStack[4];

        @Override
        VItemStack slot(int index) {
            return items[index];
        }

        @Override
        void put(int index, VItemStack item) {
            items[index] = item;
        }

        @Override
        int storageSize() {
            return 2;
        }

        @Override
        public int getSize() {
            return items.length;
        }

        @Override
        public InventoryType getType() {
            return InventoryType.PLAYER;
        }

        @Override
        public InventoryHolder getHolder() {
            return null;
        }

        @Override
        public List<HumanEntity> getViewers() {
            return List.of();
        }
    }

    private static VItemStack stack() {
        return new VItemStack(Material.STICK, 3);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException");
    }

    static void run() {
        // A stick has no block type. Supply that one host registry fact without a native server.
        Object registry = org.bukkit.Registry.BLOCK;
        try {
            var names = registry.getClass().getDeclaredField("names");
            names.setAccessible(true);
            Object previous = names.get(registry);
            names.set(registry, java.util.Set.of(org.bukkit.NamespacedKey.minecraft("air")));
            try {
                storageContracts();
            } finally {
                names.set(registry, previous);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void storageContracts() {
        Slots inventory = new Slots();
        inventory.items[2] = stack();
        ItemStack query = stack();
        check(!inventory.contains(Material.STICK), "contains(material) ignores equipment");
        check(!inventory.contains(query), "contains(stack) ignores equipment");
        check(!inventory.contains(Material.STICK, 1), "contains(material, amount) ignores equipment");
        check(!inventory.contains(query, 1), "contains(stack, amount) ignores equipment");
        check(!inventory.containsAtLeast(query, 1), "containsAtLeast ignores equipment");
        check(inventory.first(Material.STICK) == -1, "first(material) ignores equipment");
        check(inventory.first(query) == -1, "first(stack) ignores equipment");
        check(inventory.all(Material.STICK).isEmpty(), "all(material) ignores equipment");
        check(inventory.all(query).isEmpty(), "all(stack) ignores equipment");
        check(!inventory.isEmpty(), "isEmpty still includes equipment");
        check(inventory.getContents()[2] != null, "contents still include equipment");
        check(inventory.iterator(2).next() != null, "iterator still includes equipment");
        inventory.remove(Material.STICK);
        check(inventory.items[2] != null, "remove(material) preserves equipment");
        inventory.remove(query);
        check(inventory.items[2] != null, "remove(stack) preserves equipment");
        check(inventory.removeItem(query).get(0).getAmount() == 3, "removeItem returns unremoved storage amount");
        check(inventory.items[2] != null, "removeItem preserves equipment");
        check(inventory.removeItemAnySlot(query).isEmpty(), "removeItemAnySlot removes equipment explicitly");
        check(inventory.items[2] == null, "explicit any-slot removal applies");

        inventory.items[0] = stack();
        inventory.items[3] = stack();
        check(inventory.contains(Material.STICK, 3), "storage stacks are found");
        check(!inventory.contains(Material.STICK, 4), "equipment does not contribute to amount");
        check(inventory.all(query).size() == 1, "only storage matches returned");
        inventory.removeItem(stack());
        check(inventory.items[0] == null && inventory.items[3] != null, "only storage is consumed");
        inventory.clear();
        check(inventory.isEmpty(), "clear still clears all slots");
        rejects(() -> inventory.removeItem((ItemStack[]) null));
        rejects(() -> inventory.removeItem(new ItemStack[] {null}));
        rejects(() -> inventory.removeItemAnySlot((ItemStack[]) null));
        rejects(() -> inventory.removeItemAnySlot(new ItemStack[] {null}));
        System.out.println("PASS inventory storage-slot contracts");
    }

    public static void main(String[] args) {
        run();
    }
}
