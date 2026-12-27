package me.bill.fakePlayerPlugin.fakeplayer;

import org.bukkit.Tag;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.jetbrains.annotations.Nullable;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EquipmentSlotGroup;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.component.ItemAttributeModifiers;

/**
 * Picks the best melee weapon the way a player scanning the hotbar would: by what the item actually
 * does to the wielder's {@code attack_damage} / {@code attack_speed} attributes (the same item
 * component vanilla reads), so modded/datapack weapons and renamed items are judged by stats, not by
 * name. Score = expected damage per second of a full-charge swing, including Sharpness and, against the
 * mobs they work on, Smite, Bane of Arthropods and Impaling.
 */
public final class BotWeaponSelector {

    /** An empty hand: 1 damage, 4 attacks/second. */
    private static final double FIST_SCORE = (1.0) * 4.0;

    private BotWeaponSelector() {}

    /** Damage per second of this stack held in the main hand, against {@code target} if one is given. */
    public static double score(ItemStack bukkit, @Nullable LivingEntity target) {
        if (bukkit == null || bukkit.getType().isAir()) return FIST_SCORE;
        net.minecraft.world.item.ItemStack stack = CraftItemStack.asNMSCopy(bukkit);
        ItemAttributeModifiers mods =
                stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);

        double damage = 1.0; // player base
        double speed = 4.0; // player base
        boolean hasWeaponStats = false;
        for (ItemAttributeModifiers.Entry entry : mods.modifiers()) {
            if (entry.slot() != EquipmentSlotGroup.MAINHAND && entry.slot() != EquipmentSlotGroup.ANY) continue;
            AttributeModifier m = entry.modifier();
            if (m.operation() != AttributeModifier.Operation.ADD_VALUE) continue;
            if (entry.attribute().value() == Attributes.ATTACK_DAMAGE.value()) {
                damage += m.amount();
                hasWeaponStats = true;
            } else if (entry.attribute().value() == Attributes.ATTACK_SPEED.value()) {
                speed += m.amount();
            }
        }
        if (!hasWeaponStats) return FIST_SCORE;

        int sharpness = bukkit.getEnchantmentLevel(Enchantment.SHARPNESS);
        if (sharpness > 0) damage += 0.5 * sharpness + 0.5;
        if (target != null) damage += bonusAgainst(bukkit, target.getType());
        return Math.max(0.0, damage) * Math.max(0.1, speed);
    }

    /** Extra damage of the enchantments that only work on some mobs: 2.5 per level, as in vanilla. */
    private static double bonusAgainst(ItemStack weapon, EntityType type) {
        double bonus = 0.0;
        if (Tag.ENTITY_TYPES_SENSITIVE_TO_SMITE.isTagged(type)) {
            bonus += 2.5 * weapon.getEnchantmentLevel(Enchantment.SMITE);
        }
        if (Tag.ENTITY_TYPES_SENSITIVE_TO_BANE_OF_ARTHROPODS.isTagged(type)) {
            bonus += 2.5 * weapon.getEnchantmentLevel(Enchantment.BANE_OF_ARTHROPODS);
        }
        if (Tag.ENTITY_TYPES_SENSITIVE_TO_IMPALING.isTagged(type)) {
            bonus += 2.5 * weapon.getEnchantmentLevel(Enchantment.IMPALING);
        }
        return bonus;
    }

    /** Whether this stack hits harder or faster than an empty hand. */
    public static boolean isWeapon(ItemStack stack) {
        return score(stack, null) > FIST_SCORE;
    }

    /**
     * Moves the best weapon into the main hand (hotbar slot select, or a swap for inventory slots).
     *
     * @return true if the held item changed
     */
    public static boolean equipBestWeapon(Player bot, @Nullable LivingEntity target) {
        PlayerInventory inv = bot.getInventory();
        int held = inv.getHeldItemSlot();
        double bestScore = score(inv.getItem(held), target);
        int bestSlot = held;
        for (int slot = 0; slot < 36; slot++) {
            if (slot == held) continue;
            ItemStack it = inv.getItem(slot);
            if (it == null || it.getType().isAir()) continue;
            double s = score(it, target);
            if (s > bestScore + 0.01) {
                bestScore = s;
                bestSlot = slot;
            }
        }
        if (bestSlot == held) return false;

        if (bestSlot <= 8) {
            inv.setHeldItemSlot(bestSlot);
        } else {
            ItemStack heldItem = inv.getItem(held);
            inv.setItem(held, inv.getItem(bestSlot));
            inv.setItem(bestSlot, heldItem);
        }
        return true;
    }
}
