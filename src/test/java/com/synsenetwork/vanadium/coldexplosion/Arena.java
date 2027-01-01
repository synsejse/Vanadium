package com.synsenetwork.vanadium.coldexplosion;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;

import static com.synsenetwork.vanadium.live.Checks.check;

/** A creeper that explodes once it is ignited, and a pig close enough for the blast to hurt it. */
final class Arena {
    /** A creeper's fuse: ignited at the end of tick T, it explodes in tick T + 30 ({@code maxSwell}). */
    static final int FUSE = 30;

    private final int index;
    private final Creeper creeper;
    private final Mob witness;

    /** The ID of the tick at whose end the creeper was ignited, or -1. */
    private int igniteTick = -1;

    Arena(int index, Creeper creeper, Mob witness) {
        this.index = index;
        this.creeper = creeper;
        this.witness = witness;
    }

    int index() {
        return this.index;
    }

    Creeper creeper() {
        return this.creeper;
    }

    Mob witness() {
        return this.witness;
    }

    int igniteTick() {
        return this.igniteTick;
    }

    void ignite(int tick) {
        check(this.creeper.isAlive(), "arena " + this.index + "'s creeper is gone before ignition");
        this.creeper.ignite();
        this.igniteTick = tick;
    }
}
