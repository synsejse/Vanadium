package com.synsenetwork.vanadium.mob;

import org.jspecify.annotations.Nullable;

/**
 * What a body is about to do, in place of vanilla's goals.
 *
 * @param random       the state of its own random numbers, which decide everything that is left to chance
 * @param walkTurns    how many turns it goes on walking, or searching for a way, at most; 0 while it stands
 * @param targetX      where it walks to, as {@code targetZ}
 * @param blockedTurns how many turns in a row something was in its way
 * @param searches     how many searches for a way the walk has begun
 * @param route        the way around what is between it and the target; null while it walks straight there
 * @param lookTurns    how many turns its head stays turned; 0 while it looks ahead
 * @param watching     whether it looks at the player nearby, instead of at {@code lookYRot}
 * @param chores       what it does besides; a sheep that eats neither walks nor looks around
 * @param hunt         whom it walks to, if it hunts, in place of strolling
 */
record MobIntent(long random, int walkTurns, double targetX, double targetZ, int blockedTurns, int searches,
                 @Nullable MobRoute route, int lookTurns, boolean watching, float lookYRot, MobChores chores,
                 MobHunt hunt) {
    /** Stands and looks ahead. */
    static MobIntent none(long random) {
        return new MobIntent(random, 0, 0.0, 0.0, 0, 0, null, 0, false, 0.0F, MobChores.NONE, MobHunt.NONE);
    }

    boolean isWalking() {
        return this.walkTurns > 0;
    }

    /** Begins another walk, straight to the target. */
    MobIntent walkTo(double targetX, double targetZ, int walkTurns) {
        return new MobIntent(this.random, walkTurns, targetX, targetZ, 0, 0, null, this.lookTurns, this.watching,
                this.lookYRot, this.chores, this.hunt);
    }

    /** The same walk to where the target has moved. */
    MobIntent withTarget(double targetX, double targetZ) {
        return new MobIntent(this.random, this.walkTurns, targetX, targetZ, this.blockedTurns, this.searches,
                this.route, this.lookTurns, this.watching, this.lookYRot, this.chores, this.hunt);
    }

    MobIntent stand() {
        return new MobIntent(this.random, 0, 0.0, 0.0, 0, 0, null, this.lookTurns, this.watching, this.lookYRot,
                this.chores, this.hunt);
    }

    /** The same walk with so many turns left. */
    MobIntent withTurns(int walkTurns, int blockedTurns) {
        return new MobIntent(this.random, walkTurns, this.targetX, this.targetZ, blockedTurns, this.searches,
                this.route, this.lookTurns, this.watching, this.lookYRot, this.chores, this.hunt);
    }

    /** The same walk on another route, with so many turns for it. */
    MobIntent withRoute(MobRoute route, int walkTurns, int searches) {
        return new MobIntent(this.random, walkTurns, this.targetX, this.targetZ, 0, searches, route, this.lookTurns,
                this.watching, this.lookYRot, this.chores, this.hunt);
    }

    MobIntent withLook(int lookTurns, boolean watching, float lookYRot) {
        return new MobIntent(this.random, this.walkTurns, this.targetX, this.targetZ, this.blockedTurns,
                this.searches, this.route, lookTurns, watching, lookYRot, this.chores, this.hunt);
    }

    MobIntent withRandom(long random) {
        return new MobIntent(random, this.walkTurns, this.targetX, this.targetZ, this.blockedTurns, this.searches,
                this.route, this.lookTurns, this.watching, this.lookYRot, this.chores, this.hunt);
    }

    MobIntent withChores(MobChores chores) {
        return new MobIntent(this.random, this.walkTurns, this.targetX, this.targetZ, this.blockedTurns,
                this.searches, this.route, this.lookTurns, this.watching, this.lookYRot, chores, this.hunt);
    }

    MobIntent withHunt(MobHunt hunt) {
        return hunt == this.hunt ? this : new MobIntent(this.random, this.walkTurns, this.targetX, this.targetZ,
                this.blockedTurns, this.searches, this.route, this.lookTurns, this.watching, this.lookYRot,
                this.chores, hunt);
    }
}
