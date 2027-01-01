package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.spawning.NaturalSpawns;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gives {@link NaturalSpawns} its two places in a tick: before vanilla chooses where mobs may spawn, when the mobs are
 * counted, and after that.
 */
@Mixin(ServerChunkCache.class)
public abstract class SpawnAreaTickMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    private boolean spawnEnemies;

    @Inject(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;collectSpawningChunks(Ljava/util/List;)V"))
    private void vanadium$addMonsters(ProfilerFiller profiler, CallbackInfo ci) {
        NaturalSpawns spawns = NaturalSpawns.of(this.level);
        if (spawns != null) {
            spawns.beginTick(this.spawnEnemies);
        }
    }

    @Inject(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;forEachBlockTickingChunk(Ljava/util/function/Consumer;)V"))
    private void vanadium$sendStarts(ProfilerFiller profiler, CallbackInfo ci) {
        NaturalSpawns spawns = NaturalSpawns.of(this.level);
        if (spawns != null) {
            spawns.endTick();
        }
    }
}
