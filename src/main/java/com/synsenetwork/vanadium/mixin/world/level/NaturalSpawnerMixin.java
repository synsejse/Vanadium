package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import com.synsenetwork.vanadium.spawning.SpawnStateAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/** Counts mobs in slices ({@link SpawnPreparation}) and spawns without allocating per chunk. */
@Mixin(NaturalSpawner.class)
public abstract class NaturalSpawnerMixin {
    @ModifyExpressionValue(method = "createState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getAllEntities()Ljava/lang/Iterable;"))
    private static Iterable<Entity> vanadium$countSlice(Iterable<Entity> original) {
        return SpawnPreparation.entitiesForCount(original);
    }

    /**
     * Reuses cached {@code state::canSpawn} / {@code state::afterSpawn} references and walks {@code categories}
     * by index instead of allocating two capturing lambdas and a list iterator per chunk.
     */
    @WrapMethod(method = "spawnForChunk")
    private static void vanadium$spawnForChunk(
            ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state, List<MobCategory> categories,
            Operation<Void> original) {
        if (!Vanadium.config().fastPaths) {
            original.call(level, chunk, state, categories);
            return;
        }

        vanadium$spawnForChunkFast(level, chunk, state, categories);
    }

    @Unique
    private static void vanadium$spawnForChunkFast(
            ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state, List<MobCategory> categories) {
        ProfilerFiller profiler = Profiler.get();
        profiler.push("spawner");
        SpawnStateAccess access = (SpawnStateAccess) state;
        NaturalSpawner.SpawnPredicate canSpawn = access.vanadium$canSpawnPredicate();
        NaturalSpawner.AfterSpawnCallback afterSpawn = access.vanadium$afterSpawnCallback();
        ChunkPos pos = chunk.getPos();
        for (int i = 0, size = categories.size(); i < size; i++) {
            MobCategory category = categories.get(i);
            if (access.vanadium$canSpawnForCategoryLocal(category, pos)) {
                NaturalSpawner.spawnCategoryForChunk(category, level, chunk, canSpawn, afterSpawn);
            }
        }
        profiler.pop();
    }
}
