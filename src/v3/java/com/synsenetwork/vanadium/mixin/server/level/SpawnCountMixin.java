package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.spawning.SpawnCounts;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Vanilla goes through all entities of the level in each tick before anything spawns. {@link SpawnCounts} knows. */
@Mixin(ServerChunkCache.class)
public abstract class SpawnCountMixin {
    @WrapOperation(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/NaturalSpawner;createState(ILnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/world/level/NaturalSpawner$ChunkGetter;"
                    + "Lnet/minecraft/world/level/LocalMobCapCalculator;)"
                    + "Lnet/minecraft/world/level/NaturalSpawner$SpawnState;"))
    private NaturalSpawner.SpawnState vanadium$createState(int spawnableChunks, ServerLevel level,
            NaturalSpawner.ChunkGetter chunks, LocalMobCapCalculator caps,
            Operation<NaturalSpawner.SpawnState> original) {
        SpawnCounts counts = SpawnCounts.of(level);
        NaturalSpawner.SpawnState state = counts == null ? null : counts.createState(spawnableChunks);
        return state == null ? original.call(spawnableChunks, level, chunks, caps) : state;
    }
}
