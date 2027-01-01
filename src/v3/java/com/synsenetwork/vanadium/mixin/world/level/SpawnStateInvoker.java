package com.synsenetwork.vanadium.mixin.world.level;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The caps and spawn costs of a tick, which vanilla only asks for from within its own spawning. Server thread. */
@Mixin(NaturalSpawner.SpawnState.class)
public interface SpawnStateInvoker {
    /** In the whole level. */
    @Invoker("canSpawnForCategoryGlobal")
    boolean vanadium$hasRoom(MobCategory category);

    /** For a player near the chunk. */
    @Invoker("canSpawnForCategoryLocal")
    boolean vanadium$hasRoomNear(MobCategory category, ChunkPos chunk);

    /** Whether the biome's spawn costs allow one more here. */
    @Invoker("canSpawn")
    boolean vanadium$canSpawn(EntityType<?> type, Level level, BlockPos pos, ChunkAccess chunk);

    @Invoker("afterSpawn")
    void vanadium$afterSpawn(Mob mob, ChunkAccess chunk);
}
