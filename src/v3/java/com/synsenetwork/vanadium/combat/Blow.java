package com.synsenetwork.vanadium.combat;

import org.jspecify.annotations.Nullable;

/**
 * What a turn has decided about a strike: everything that vanilla's attack would work out itself.
 *
 * @param weapon    what it was decided with
 * @param damage    before the target's cooldown and armour
 * @param dealt     what the target loses of its absorption and health, if the impact isn't {@link Impact#NONE}
 * @param sprintHit whether the sprint adds knockback, which ends it
 * @param push      the hit's own, or null if there is none or vanilla has to find its direction
 * @param extraPush the weapon's and the sprint's together, or null likewise
 * @param revision  the one of {@code before} in the target's published life
 * @param after     equal to {@code before} if the target isn't hurt
 */
public record Blow(Weapon weapon, float damage, float dealt, Impact impact, boolean sprintHit, boolean critical,
                   boolean sweep, @Nullable Push push, @Nullable Push extraPush, Target before, long revision,
                   Target after) {
    boolean hurts() {
        return this.impact != Impact.NONE;
    }

    /** Whether the live fighters are still those that it was decided for. Null stands for what only vanilla knows. */
    boolean isFor(@Nullable Weapon weapon, @Nullable Target target, int tick) {
        return this.weapon.equals(weapon) && target != null && this.before.isLike(target)
                && target.impactOf(this.damage, tick) == this.impact;
    }
}
