package com.synsenetwork.vanadium.spawning;

import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;

/**
 * Duck interface on {@code NaturalSpawner.SpawnState} to refresh lock-free counters after merging partial states
 * and expose cached callback references for {@code NaturalSpawner.spawnForChunk}.
 */
public interface SpawnStateAccess {
    void vanadium$syncCategoryCounts();

    boolean vanadium$canSpawnForCategoryLocal(MobCategory category, ChunkPos pos);

    NaturalSpawner.SpawnPredicate vanadium$canSpawnPredicate();

    NaturalSpawner.AfterSpawnCallback vanadium$afterSpawnCallback();
}
