package com.synsenetwork.vanadium.machine;

/** What {@link MachineTurns} keeps up to date in a live hopper while vanilla doesn't tick it. Server thread. */
public interface HopperAccess {
    /** Vanilla's {@code cooldownTime}, in ticks; 0 or less if the hopper can move items. */
    int vanadium$cooldown();

    void vanadium$setCooldown(int ticks);

    /** The game time of the hopper's latest tick, which vanilla compares when one hopper fills another. */
    long vanadium$tickedGameTime();

    void vanadium$setTickedGameTime(long gameTime);
}
