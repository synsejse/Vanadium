package com.synsenetwork.vanadium.combat;

import org.jspecify.annotations.Nullable;

/**
 * A strike while vanilla's attack carries it out, for the two entities' mixins. What concerns the target is given out
 * once, because a mod may hurt it again from inside the attack. Server thread.
 */
public final class LandingBlow {
    private final float charge;
    private final @Nullable Blow blow;

    private boolean dealt;
    private boolean pushed;
    private boolean pushedExtra;

    /**
     * @param charge what the click has used up
     * @param blow   null if vanilla works out everything else
     */
    LandingBlow(float charge, @Nullable Blow blow) {
        this.charge = charge;
        this.blow = blow;
    }

    public float charge() {
        return this.charge;
    }

    /** Null if vanilla works it out. */
    public @Nullable Blow blow() {
        return this.blow;
    }

    /** The blow for the first damage that the target's armour would take off, then null. */
    public @Nullable Blow takeDamage() {
        if (this.dealt) {
            return null;
        }
        this.dealt = true;
        return this.blow;
    }

    /**
     * Each of the two knockbacks once, then null. Also null if vanilla has to work it out.
     *
     * @param extra the one that vanilla adds for the weapon and the sprint
     */
    public @Nullable Push takePush(boolean extra) {
        if (this.blow == null || (extra ? this.pushedExtra : this.pushed)) {
            return null;
        }
        if (extra) {
            this.pushedExtra = true;
            return this.blow.extraPush();
        }
        this.pushed = true;
        return this.blow.push();
    }
}
