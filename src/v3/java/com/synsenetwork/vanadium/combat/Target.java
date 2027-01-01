package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * An animal's life and defences as its open strikes have them. Published with the first of them, and changed by the
 * attackers' turns. The live animal stays the authority: nothing of this is saved.
 *
 * @param lastHurt    how hard it was hit last, before its armour
 * @param cooldownEnd the {@code tickCount} of the animal at which its hurt cooldown is over, or 0 if it is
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
     * Server thread. Null if only vanilla knows what a hit does to it: for other entities than grown pigs, cows, sheep
     * and chickens, and while it has equipment or effects.
     */
    static @Nullable Target of(Entity entity) {
        Class<?> type = entity.getClass();
        if (type != Pig.class && type != Cow.class && type != Sheep.class && type != Chicken.class) {
            return null;
        }
        Animal animal = (Animal) entity;
        if (animal.isRemoved() || !animal.isAlive() || animal.isBaby() || animal.isInvulnerable()
                || animal.isUsingItem() || !animal.getActiveEffects().isEmpty()) {
            return null;
        }
        for (EquipmentSlot slot : EquipmentSlot.VALUES) {
            if (animal.hasItemInSlot(slot)) {
                return null;
            }
        }

        int cooldown = animal.damageCooldownTime;
        return new Target(animal.getHealth(), animal.getAbsorptionAmount(), animal.getArmorValue(),
                (float) animal.getAttributeValue(Attributes.ARMOR_TOUGHNESS),
                animal.getAttributeValue(Attributes.KNOCKBACK_RESISTANCE),
                ((StruckEntityAccess) animal).vanadium$lastHurt(), cooldown == 0 ? 0 : animal.tickCount + cooldown);
    }

    /**
     * @param damage before its armour
     * @param tick   the animal's {@code tickCount}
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
