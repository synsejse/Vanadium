package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * The life and defences of a mob or player as the open strikes on it have them. Published with the first of them, and
 * changed by the attackers' turns. The live entity stays the authority: nothing of this is saved.
 *
 * @param lastHurt    how hard it was hit last, before its armour
 * @param cooldownEnd the {@code tickCount} of the entity at which its hurt cooldown is over, or 0 if it is
 */
record Target(float health, float absorption, int armor, float toughness, double knockbackResistance, float lastHurt,
              int cooldownEnd) {
    private static final Kind<Target> KIND = Kind.inMemory(221, "attack target");

    /** In ticks. Vanilla gives all of it after a full hit, and takes the last hit off others during the first half. */
    static final int HURT_COOLDOWN = 20;
    private static final int PROTECTED_COOLDOWN = 10;

    static SlotKey<Target> key(int dimension, UUID entity) {
        return new SlotKey<>(dimension, KIND, entity.getMostSignificantBits(), entity.getLeastSignificantBits());
    }

    /**
     * Server thread. Null if only vanilla knows what a hit does to the entity: if it is of another type, sleeps, uses
     * an item such as a shield, has effects or equipment that changes more than its attributes, or if vanilla would
     * refuse the hit, as between players of one team.
     *
     * @param source the hit's, with the attacker
     */
    static @Nullable Target of(Entity entity, DamageSource source) {
        if (!isOfKnownType(entity)) {
            return null;
        }
        LivingEntity living = (LivingEntity) entity;
        if (!living.isAlive() || living.isBaby() || living.isSleeping() || living.isUsingItem()
                || !living.getActiveEffects().isEmpty()
                || living.isInvulnerableTo((ServerLevel) living.level(), source)) {
            return null;
        }
        if (living instanceof ServerPlayer player && (player.getAbilities().invulnerable
                || source.getEntity() instanceof Player attacker && !player.canHarmPlayer(attacker))) {
            return null;
        }
        for (EquipmentSlot slot : EquipmentSlot.VALUES) {
            ItemStack stack = living.getItemBySlot(slot);
            if (!stack.isEmpty() && !(living instanceof ServerPlayer && isPlain(stack))) {
                return null;
            }
        }

        int cooldown = living.damageCooldownTime;
        return new Target(living.getHealth(), living.getAbsorptionAmount(), living.getArmorValue(),
                (float) living.getAttributeValue(Attributes.ARMOR_TOUGHNESS),
                living.getAttributeValue(Attributes.KNOCKBACK_RESISTANCE),
                ((StruckEntityAccess) living).vanadium$lastHurt(), cooldown == 0 ? 0 : living.tickCount + cooldown);
    }

    /** By exact class: a subclass, such as a husk or one of a mod, may take a hit in its own way. */
    private static boolean isOfKnownType(Entity entity) {
        Class<?> type = entity.getClass();
        return type == ServerPlayer.class || type == Zombie.class || type == Pig.class || type == Cow.class
                || type == Sheep.class || type == Chicken.class;
    }

    /** Whether an item that a player wears or holds does no more against a hit than its attributes say. */
    private static boolean isPlain(ItemStack stack) {
        return !stack.isEnchanted() && !stack.has(DataComponents.DEATH_PROTECTION);
    }

    /**
     * @param damage before its armour
     * @param tick   the entity's {@code tickCount}
     */
    Impact impactOf(float damage, int tick) {
        if (this.health <= 0.0F) {
            return Impact.NONE;
        }
        if (this.cooldownEnd - tick <= PROTECTED_COOLDOWN) {
            return Impact.FULL;
        }
        return damage <= this.lastHurt ? Impact.NONE : Impact.DIFFERENCE;
    }

    /** Whether a hit does the same to both, but for the cooldown, which goes on while a strike is open. */
    boolean isLike(Target other) {
        return this.health == other.health && this.absorption == other.absorption && this.armor == other.armor
                && this.toughness == other.toughness && this.knockbackResistance == other.knockbackResistance
                && this.lastHurt == other.lastHurt;
    }

    /** What is left of a hit that gets past the cooldown. */
    float afterArmor(float damage) {
        float resisted = Math.clamp(this.armor - damage / (2.0F + this.toughness / 4.0F), this.armor * 0.2F, 20.0F);
        return damage * (1.0F - resisted / 25.0F);
    }

    /**
     * @param dealt  after the armour
     * @param damage before it
     */
    Target hurt(float dealt, float damage, int cooldownEnd) {
        float hurt = Math.max(dealt - this.absorption, 0.0F);
        float absorptionLeft = this.absorption - (dealt - hurt);
        return new Target(Math.max(this.health - hurt, 0.0F), Math.max(absorptionLeft - hurt, 0.0F), this.armor,
                this.toughness, this.knockbackResistance, damage, cooldownEnd);
    }
}
