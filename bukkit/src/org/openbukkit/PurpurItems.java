// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import com.google.common.collect.Multimap;
import java.util.Collection;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.data.BlockData;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockDataMeta;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.Repairable;

/**
 * Direct ItemStack operations for plugins compiled against Purpur. LayerLoader exposes the
 * public static methods below on the API class. Each edit commits the new meta exactly once.
 */
@SuppressWarnings({"deprecation", "removal"})
public final class PurpurItems {
    private PurpurItems() {}

    private static void edit(ItemStack stack, Consumer<ItemMeta> change) {
        ItemMeta copy = stack.getItemMeta();
        change.accept(copy);
        stack.setItemMeta(copy);
    }

    private static boolean update(ItemStack stack, Predicate<ItemMeta> change) {
        ItemMeta copy = stack.getItemMeta();
        boolean result = change.test(copy);
        stack.setItemMeta(copy);
        return result;
    }

    public static String getDisplayName(ItemStack stack) {
        return stack.getItemMeta().getDisplayName();
    }

    public static void setDisplayName(ItemStack stack, String name) {
        edit(stack, meta -> meta.setDisplayName(name));
    }

    public static boolean hasDisplayName(ItemStack stack) {
        return stack.hasItemMeta() && stack.getItemMeta().hasDisplayName();
    }

    public static boolean hasLore(ItemStack stack) {
        return stack.hasItemMeta() && stack.getItemMeta().hasLore();
    }

    public static boolean hasEnchant(ItemStack stack, Enchantment enchantment) {
        return stack.hasItemMeta() && stack.getItemMeta().hasEnchant(enchantment);
    }

    public static boolean hasEnchants(ItemStack stack) {
        return stack.hasItemMeta() && stack.getItemMeta().hasEnchants();
    }

    public static int getEnchantLevel(ItemStack stack, Enchantment enchantment) {
        return stack.getItemMeta().getEnchantLevel(enchantment);
    }

    public static Map<Enchantment, Integer> getEnchants(ItemStack stack) {
        return stack.getItemMeta().getEnchants();
    }

    public static boolean addEnchant(ItemStack stack, Enchantment enchantment, int level, boolean unrestricted) {
        return update(stack, meta -> meta.addEnchant(enchantment, level, unrestricted));
    }

    public static boolean removeEnchant(ItemStack stack, Enchantment enchantment) {
        return update(stack, meta -> meta.removeEnchant(enchantment));
    }

    public static boolean hasConflictingEnchant(ItemStack stack, Enchantment enchantment) {
        return stack.hasItemMeta() && stack.getItemMeta().hasConflictingEnchant(enchantment);
    }

    public static boolean hasCustomModelData(ItemStack stack) {
        return stack.hasItemMeta() && stack.getItemMeta().hasCustomModelData();
    }

    public static int getCustomModelData(ItemStack stack) {
        return stack.getItemMeta().getCustomModelData();
    }

    public static void setCustomModelData(ItemStack stack, Integer value) {
        edit(stack, meta -> meta.setCustomModelData(value));
    }

    public static boolean hasBlockData(ItemStack stack) {
        return stack.hasItemMeta() && ((BlockDataMeta) stack.getItemMeta()).hasBlockData();
    }

    public static BlockData getBlockData(ItemStack stack, Material type) {
        return ((BlockDataMeta) stack.getItemMeta()).getBlockData(type);
    }

    public static void setBlockData(ItemStack stack, BlockData block) {
        edit(stack, meta -> ((BlockDataMeta) meta).setBlockData(block));
    }

    public static boolean hasRepairCost(ItemStack stack) {
        return stack.hasItemMeta() && ((Repairable) stack.getItemMeta()).hasRepairCost();
    }

    public static int getRepairCost(ItemStack stack) {
        return ((Repairable) stack.getItemMeta()).getRepairCost();
    }

    public static void setRepairCost(ItemStack stack, int cost) {
        edit(stack, meta -> ((Repairable) meta).setRepairCost(cost));
    }

    public static boolean isUnbreakable(ItemStack stack) {
        return stack.hasItemMeta() && stack.getItemMeta().isUnbreakable();
    }

    public static void setUnbreakable(ItemStack stack, boolean enabled) {
        edit(stack, meta -> meta.setUnbreakable(enabled));
    }

    public static String getLocalizedName(ItemStack stack) {
        return stack.getItemMeta().getLocalizedName();
    }

    public static void setLocalizedName(ItemStack stack, String name) {
        edit(stack, meta -> meta.setLocalizedName(name));
    }

    public static boolean hasLocalizedName(ItemStack stack) {
        return stack.hasItemMeta() && stack.getItemMeta().hasLocalizedName();
    }

    public static void repair(ItemStack stack) {
        repair(stack, 1);
    }

    public static void repair(ItemStack stack, int amount) {
        damage(stack, -amount);
    }

    public static boolean damage(ItemStack stack) {
        return damage(stack, 1);
    }

    public static boolean damage(ItemStack stack, int amount) {
        return damage(stack, amount, false);
    }

    private static boolean purpurArmor(Material material) {
        if (material == Material.TURTLE_HELMET) return true;
        String key = material.name();
        int split = key.indexOf('_');
        if (split < 0) return false;
        return switch (key.substring(0, split)) {
            case "LEATHER", "CHAINMAIL", "IRON", "GOLDEN", "DIAMOND", "NETHERITE" ->
                    switch (key.substring(split + 1)) {
                        case "BOOTS", "HELMET", "LEGGINGS", "CHESTPLATE" -> true;
                        default -> false;
                    };
            default -> false;
        };
    }

    public static boolean damage(ItemStack stack, int amount, boolean ignoreUnbreaking) {
        // Purpur 2670 applies Unbreaking even through the boolean overload and only breaks
        // beyond the material limit. Keep those observable semantics for binary compatibility.
        Damageable meta = (Damageable) stack.getItemMeta();
        int delta = amount;
        int level = amount > 0 ? meta.getEnchantLevel(Enchantment.UNBREAKING) : 0;
        if (level > 0) {
            boolean armor = purpurArmor(stack.getType());
            var random = java.util.concurrent.ThreadLocalRandom.current();
            delta = 0;
            for (int i = 0; i < amount; i++) {
                if (armor ? random.nextFloat() >= 0.6f : random.nextInt(level + 1) == 0) delta++;
            }
        }
        int result = meta.getDamage() + delta;
        if (delta != 0 || amount == 0) {
            meta.setDamage(result);
            stack.setItemMeta(meta);
        }
        if (result <= stack.getType().getMaxDurability()) return false;
        if (stack.getAmount() > 0) stack.setAmount(0);
        return true;
    }

    public static boolean hasDamage(ItemStack stack) {
        return stack.hasItemMeta() && ((Damageable) stack.getItemMeta()).hasDamage();
    }

    public static int getDamage(ItemStack stack) {
        return ((Damageable) stack.getItemMeta()).getDamage();
    }

    public static void setDamage(ItemStack stack, int amount) {
        edit(stack, meta -> ((Damageable) meta).setDamage(amount));
    }

    public static boolean hasAttributeModifiers(ItemStack stack) {
        return stack.hasItemMeta() && stack.getItemMeta().hasAttributeModifiers();
    }

    public static Multimap<Attribute, AttributeModifier> getAttributeModifiers(ItemStack stack) {
        return stack.getItemMeta().getAttributeModifiers();
    }

    public static Collection<AttributeModifier> getAttributeModifiers(ItemStack stack, Attribute attribute) {
        return stack.getItemMeta().getAttributeModifiers(attribute);
    }

    public static Multimap<Attribute, AttributeModifier> getAttributeModifiers(ItemStack stack, EquipmentSlot slot) {
        return stack.getItemMeta().getAttributeModifiers(slot);
    }

    public static boolean addAttributeModifier(ItemStack stack, Attribute attribute, AttributeModifier modifier) {
        return update(stack, meta -> meta.addAttributeModifier(attribute, modifier));
    }

    public static void setAttributeModifiers(ItemStack stack, Multimap<Attribute, AttributeModifier> values) {
        edit(stack, meta -> meta.setAttributeModifiers(values));
    }

    public static boolean removeAttributeModifier(ItemStack stack, Attribute attribute) {
        return update(stack, meta -> meta.removeAttributeModifier(attribute));
    }

    public static boolean removeAttributeModifier(ItemStack stack, EquipmentSlot slot) {
        return update(stack, meta -> meta.removeAttributeModifier(slot));
    }

    public static boolean removeAttributeModifier(ItemStack stack, Attribute attribute, AttributeModifier modifier) {
        return update(stack, meta -> meta.removeAttributeModifier(attribute, modifier));
    }
}
