package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.travel.LiveCandidateLoad;
import com.synsenetwork.vanadium.travel.SpawnSearch;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/**
 * Vanilla loads the chunk of a place where a player may spawn for one tick, and looks at it in a callback, which a
 * busy server runs later. It also looks for collisions in the blocks next to it, which can be in other chunks. What
 * isn't there any more, or not yet, the server thread waits for. A {@link SpawnSearch} keeps all of these chunks until
 * vanilla has looked.
 */
@Mixin(PlayerSpawnFinder.class)
public abstract class SpawnCandidateMixin {
    @Shadow
    @Final
    private CompletableFuture<Vec3> finishedFuture;

    @Unique
    private SpawnSearch vanadium$search;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$beginSearch(CallbackInfo ci) {
        this.vanadium$search = new SpawnSearch(this.finishedFuture);
    }

    /** Vanilla's radius is 0. The neighbours that are needed get a ticket each instead. */
    @WrapOperation(method = "scheduleCandidate", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;addTicketAndLoadWithRadius("
                    + "Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<?> vanadium$keepChunks(ServerChunkCache source, TicketType type, ChunkPos chunk,
                                                     int radius, Operation<CompletableFuture<?>> original,
                                                     int candidateX, int candidateZ) {
        return this.vanadium$search.lookAt(new LiveCandidateLoad(source, candidateX, candidateZ,
                (ownType, needed) -> original.call(source, ownType, needed, radius)));
    }

    @WrapOperation(method = "scheduleCandidate", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;whenCompleteAsync("
                    + "Ljava/util/function/BiConsumer;Ljava/util/concurrent/Executor;)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<?> vanadium$lookUnlessEnded(CompletableFuture<?> loaded,
                                                          BiConsumer<Object, Throwable> callback, Executor server,
                                                          Operation<CompletableFuture<?>> original) {
        return original.call(loaded, this.vanadium$search.unlessEnded(callback), server);
    }
}
