package com.synsenetwork.vanadium.spawning;

import net.minecraft.world.entity.MobCategory;
import org.jspecify.annotations.Nullable;

/** One entity in {@link CountedMobs}, which alone changes it. Server thread. */
final class SpawnMember {
    final MobCategory category;

    /** Whether it counts for the players nearby. In vanilla only a {@code Mob} does, others just for the level. */
    final boolean countsForPlayers;

    int chunkX;
    int chunkZ;

    /** False while the entity is persistent, and once it has gone. */
    boolean isCounted;

    /** Null if it has none, or nobody has looked yet. */
    @Nullable MobCharge charge;

    SpawnMember(MobCategory category, boolean countsForPlayers, int chunkX, int chunkZ) {
        this.category = category;
        this.countsForPlayers = countsForPlayers;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }
}
