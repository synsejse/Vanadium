package com.synsenetwork.vanadium.boundary.mixin.server.level;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/** A worker would wait in {@code getChunk} until the server thread has the chunk. New terrain reads its own region. */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheGuardMixin {
    @Inject(method = "getChunk", at = @At("HEAD"))
    private void vanadium$guardChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
            CallbackInfoReturnable<ChunkAccess> cir) {
        WorkerBoundary.keepOutOfChunk("ServerChunkCache.getChunk", chunkX, chunkZ);
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"))
    private void vanadium$guardChunkNow(int chunkX, int chunkZ, CallbackInfoReturnable<LevelChunk> cir) {
        WorkerBoundary.keepOutOfChunk("ServerChunkCache.getChunkNow", chunkX, chunkZ);
    }

    @Inject(method = "getChunkFuture", at = @At("HEAD"))
    private void vanadium$guardChunkFuture(int chunkX, int chunkZ, ChunkStatus status, boolean load,
            CallbackInfoReturnable<CompletableFuture<ChunkResult<ChunkAccess>>> cir) {
        WorkerBoundary.keepOutOfChunk("ServerChunkCache.getChunkFuture", chunkX, chunkZ);
    }

    @Inject(method = "getChunkForLighting", at = @At("HEAD"))
    private void vanadium$guardChunkForLighting(int chunkX, int chunkZ, CallbackInfoReturnable<LightChunk> cir) {
        WorkerBoundary.keepOutOfChunk("ServerChunkCache.getChunkForLighting", chunkX, chunkZ);
    }

    @Inject(method = "blockChanged", at = @At("HEAD"))
    private void vanadium$guardBlockChanged(CallbackInfo ci) {
        WorkerBoundary.keepOut("ServerChunkCache.blockChanged");
    }
}
