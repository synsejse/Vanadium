package com.synsenetwork.vanadium.spawning;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.jspecify.annotations.Nullable;

/** Vanilla's caps per player, answered by a {@link MobHeadroom}. Vanilla's own maps stay empty. Server thread. */
final class SpawnCaps extends LocalMobCapCalculator {
    /** Null if nothing may spawn in this tick. */
    private final @Nullable MobHeadroom headroom;

    SpawnCaps(ChunkMap chunks, @Nullable MobHeadroom headroom) {
        super(chunks);
        this.headroom = headroom;
    }

    @Override
    public void addMob(ChunkPos pos, MobCategory category) {
        if (this.headroom != null) {
            this.headroom.add(category, pos.x(), pos.z());
        }
    }

    @Override
    public boolean canSpawn(MobCategory category, ChunkPos pos) {
        return this.headroom != null && this.headroom.hasRoom(category, pos.x(), pos.z());
    }
}
