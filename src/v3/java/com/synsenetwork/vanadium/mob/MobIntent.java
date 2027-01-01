package com.synsenetwork.vanadium.mob;

/**
 * What a body is about to do, in place of vanilla's goals.
 *
 * @param random       the state of its own random numbers, which decide everything that is left to chance
 * @param walkTurns    how many turns it goes on walking at most; 0 while it stands
 * @param targetX      where it walks to, as {@code targetZ}
 * @param blockedTurns how many turns in a row something was in its way
 * @param lookTurns    how many turns its head stays turned; 0 while it looks ahead
 * @param watching     whether it looks at the player nearby, instead of at {@code lookYRot}
 */
record MobIntent(long random, int walkTurns, double targetX, double targetZ, int blockedTurns, int lookTurns,
                 boolean watching, float lookYRot) {
    /** Stands and looks ahead. */
    static MobIntent none(long random) {
        return new MobIntent(random, 0, 0.0, 0.0, 0, 0, false, 0.0F);
    }

    boolean isWalking() {
        return this.walkTurns > 0;
    }
}
