package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.collections.ConcurrentIntObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gameevent.EuclideanGameEventListenerRegistry;
import net.minecraft.world.level.gameevent.GameEventListenerRegistry;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Publishes loaded and ticking chunks to {@link ParallelChunkCache}, and keeps listener registries usable from several
 * threads.
 */
@Mixin(value = LevelChunk.class, priority = 1100) // After Lithium: targets its merged listener-map setter.
public abstract class LevelChunkMixin {
    @Shadow
    protected abstract void removeGameEventListenerRegistry(int ySectionCoord);

    @Shadow
    public abstract Level getLevel();

    @Shadow
    @Final
    Level level;

    @WrapMethod(method = "getListenerRegistry")
    private synchronized GameEventListenerRegistry vanadium$getListenerRegistry(int ySectionCoord,
            Operation<GameEventListenerRegistry> original) {
        GameEventListenerRegistry dispatcher = original.call(ySectionCoord);
        if (dispatcher == null && this.level instanceof ServerLevel serverWorld) {
            return new EuclideanGameEventListenerRegistry(serverWorld, ySectionCoord,
                    this::removeGameEventListenerRegistry);
        }
        return dispatcher;
    }

    /**
     * A section keeps its registry when the last listener leaves. Another allay may have got it by then, to register
     * there, and would hear nothing any more.
     */
    @WrapMethod(method = "removeGameEventListenerRegistry")
    private void vanadium$keepListenerRegistry(int ySectionCoord, Operation<Void> original) {
        if (!Vanadium.config().enabled) {
            original.call(ySectionCoord);
        }
    }

    /**
     * Lithium's game-event dispatch reads a chunk's per-section listener map through its world storage without
     * the chunk's monitor, while listeners in other regions add and remove sections. The map it installs (lazily,
     * through this method) is concurrent. Absent when Lithium's {@code world.game_events.dispatch} is disabled;
     * vanilla reads the map only under the monitor.
     */
    @ModifyVariable(method = "setGameEventListenerRegistrySections", at = @At("HEAD"), argsOnly = true, require = 0)
    private Int2ObjectMap<GameEventListenerRegistry> vanadium$concurrentListenerSections(
            Int2ObjectMap<GameEventListenerRegistry> sections) {
        if (sections == null || sections instanceof ConcurrentIntObjectMap) {
            return sections;
        }

        ConcurrentIntObjectMap<GameEventListenerRegistry> concurrent = new ConcurrentIntObjectMap<>();
        concurrent.putAll(sections);
        return concurrent;
    }

    /** Publishes full chunks to the lock-free lookup used by worker threads. */
    @Inject(method = "setLoaded", at = @At("TAIL"))
    private void vanadium$publishLoaded(boolean loaded, CallbackInfo ci) {
        if (this.level instanceof ServerLevel serverLevel
                && serverLevel.getChunkSource() instanceof ParallelChunkCache cache) {
            cache.onChunkLoaded((LevelChunk) (Object) this, loaded);
        }
    }

    /**
     * Tracks C2ME's block-ticking flag in {@link ParallelChunkCache} so hot callers
     * ({@code ChunkMap.collectSpawningChunks}, {@code ChunkStage}, {@code isPositionTicking}) read a lock-free
     * map instead of C2ME's {@code getTickingChunk()} future wrapper. Absent without C2ME's chunk system.
     */
    @Inject(method = "c2me$setBlockTicking", at = @At("TAIL"), require = 0)
    private void vanadium$publishBlockTicking(boolean ticking, CallbackInfo ci) {
        if (this.level instanceof ServerLevel serverLevel
                && serverLevel.getChunkSource() instanceof ParallelChunkCache cache) {
            cache.onChunkBlockTicking((LevelChunk) (Object) this, ticking);
        }
    }
}
