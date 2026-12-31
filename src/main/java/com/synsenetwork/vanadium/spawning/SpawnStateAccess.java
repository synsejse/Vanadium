package com.synsenetwork.vanadium.spawning;

import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;

/** Duck interface on {@code NaturalSpawner.SpawnState}: what {@code NaturalSpawner.spawnForChunk} asks of it. */
public interface SpawnStateAccess {
    boolean vanadium$canSpawnForCategoryLocal(MobCategory category, ChunkPos pos);

    NaturalSpawner.SpawnPredicate vanadium$canSpawnPredicate();

    NaturalSpawner.AfterSpawnCallback vanadium$afterSpawnCallback();
}
