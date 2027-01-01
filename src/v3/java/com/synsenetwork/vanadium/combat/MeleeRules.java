package com.synsenetwork.vanadium.combat;

import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

/**
 * Vanilla's arithmetic of a melee hit, from {@code Player.attack} to {@code LivingEntity.knockback}, over immutable
 * inputs. In the same order and with the same types, so that not even the last digit differs. Any thread.
 */
final class MeleeRules {
    /** Above this charge a hit can be critical, sweep or use the sprint. */
    private static final float STRONG_CHARGE = 0.9F;
    private static final float CRITICAL_FACTOR = 1.5F;

    private static final float HIT_KNOCKBACK = 0.4F;
    private static final float SPRINT_KNOCKBACK = 0.5F;
    private static final float RADIANS = (float) (Math.PI / 180.0);

    private MeleeRules() {
    }

    /** @param revision the target's, for {@link Blow#revision} */
    static Blow decide(Swing swing, Attacker attacker, Target target, long revision) {
        Weapon weapon = attacker.weapon();
        float charge = swing.charge();
        boolean strong = charge > STRONG_CHARGE;
        boolean sprintHit = strong && swing.sprinting() && !attacker.sprintSpent();
        boolean critical = strong && swing.falling();
        boolean sweep = strong && !critical && !sprintHit && swing.maySweep();

        float damage = weapon.damage() * (0.2F + charge * charge * 0.8F);
        if (critical) {
            damage *= CRITICAL_FACTOR;
        }

        Impact impact = target.impactOf(damage, swing.tick());
        if (impact == Impact.NONE) {
            return new Blow(weapon, damage, 0.0F, impact, sprintHit, critical, sweep, null, null, target, revision,
                    target);
        }

        boolean full = impact == Impact.FULL;
        float dealt = target.afterArmor(full ? damage : damage - target.lastHurt());
        Target after = target.hurt(dealt, damage,
                full ? swing.tick() + Target.HURT_COOLDOWN : target.cooldownEnd());
        Push push = full ? Push.of(HIT_KNOCKBACK, target.knockbackResistance(), swing.from().x - swing.at().x,
                swing.from().z - swing.at().z) : null;
        return new Blow(weapon, damage, dealt, impact, sprintHit, critical, sweep, push,
                extraPush(weapon, sprintHit, target, swing.yRot()), target, revision, after);
    }

    /** Where the attacker looks, wherever the target stands. */
    private static @Nullable Push extraPush(Weapon weapon, boolean sprintHit, Target target, float yRot) {
        float strength = weapon.knockback() / 2.0F + (sprintHit ? SPRINT_KNOCKBACK : 0.0F);
        if (strength <= 0.0F) {
            return null;
        }
        return Push.of(strength, target.knockbackResistance(), Mth.sin(yRot * RADIANS), -Mth.cos(yRot * RADIANS));
    }
}
