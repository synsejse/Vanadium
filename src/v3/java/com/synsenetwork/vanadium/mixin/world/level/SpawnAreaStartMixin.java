package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.spawning.NaturalSpawns;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla looks around every start at once, for each chunk in each tick. {@link NaturalSpawns} has workers do that for
 * monsters on dry land.
 */
@Mixin(NaturalSpawner.class)
public abstract class SpawnAreaStartMixin {
    @WrapOperation(method = "spawnCategoryForChunk", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/NaturalSpawner;spawnCategoryForPosition("
                    + "Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;"
                    + "Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V"))
    private static void vanadium$takeStart(MobCategory category, ServerLevel level, ChunkAccess chunk, BlockPos start,
                                           NaturalSpawner.SpawnPredicate extraTest,
                                           NaturalSpawner.AfterSpawnCallback spawnCallback,
                                           Operation<Void> original) {
        NaturalSpawns spawns = NaturalSpawns.of(level);
        if (spawns == null || !spawns.take(category, chunk, start)) {
            original.call(category, level, chunk, start, extraTest, spawnCallback);
        }
    }
}
