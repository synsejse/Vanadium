package com.synsenetwork.vanadium.combat;

import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.AirItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * What a player's main hand does to whom it hits, with everything else that changes the player's attributes. Its wear
 * is left out: a hit wears it out, and the next one may be open already.
 *
 * @param damage    of a fully charged hit, before a critical one and the target's armour
 * @param knockback vanilla's attribute, which counts half
 */
record Weapon(Item item, float damage, float knockback) {
    /** Server thread. Null if only vanilla knows what the hit does. */
    static @Nullable Weapon of(ServerPlayer player) {
        ItemStack stack = player.getMainHandItem();
        if (player.isAutoSpinAttack() || stack.isEnchanted() || stack.has(DataComponents.DAMAGE_TYPE)
                || !isSimple(stack.getItem())) {
            return null;
        }

        float damage = (float) player.getAttributeValue(Attributes.ATTACK_DAMAGE);
        // Vanilla's attack does nothing to the target then.
        return damage <= 0.0F ? null
                : new Weapon(stack.getItem(), damage, (float) player.getAttributeValue(Attributes.ATTACK_KNOCKBACK));
    }

    /** One that adds no damage of its own, as a mace does. By exact class, as a mod's may. Tools have none. */
    private static boolean isSimple(Item item) {
        Class<?> type = item.getClass();
        return type == Item.class || type == BlockItem.class || type == AirItem.class;
    }
}
