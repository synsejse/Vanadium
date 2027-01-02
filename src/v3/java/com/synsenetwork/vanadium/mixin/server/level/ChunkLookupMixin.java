package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.column.ChunkLookup;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vanilla's server thread waits for a chunk that is still loading even if the caller can do without it, and generates
 * it if nobody has asked for it. Here such a caller gets what is there. It passes by vanilla's cache of four chunks,
 * which also remembers that a chunk was missing. Other threads go vanilla's way, and so do callers that need the chunk.
 *
 * <p>Vanilla also says that it has a chunk as soon as a ticket asks for it. Who hears that reads the chunk next, a
 * height for example, and waits for its generation. Here the server thread has the chunks that it can read at once.
 *
 * <p>Injections rather than wrapped methods: those would box the arguments of every block that the level reads.
 */
@Mixin(ServerChunkCache.class)
public abstract class ChunkLookupMixin {
    @Shadow
    @Final
    private Thread mainThread;

    @Shadow
    protected abstract @Nullable ChunkHolder getVisibleChunkIfPresent(long key);

    @Shadow
    protected abstract boolean chunkAbsent(@Nullable ChunkHolder holder, int targetTicketLevel);

    @Inject(method = "getChunk", at = @At("HEAD"), cancellable = true)
    private void vanadium$findChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
            CallbackInfoReturnable<@Nullable ChunkAccess> cir) {
        if (!load && Thread.currentThread() == this.mainThread) {
            cir.setReturnValue(ChunkLookup.find(
                    this.getVisibleChunkIfPresent(ChunkPos.pack(chunkX, chunkZ)), status));
        }
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"), cancellable = true)
    private void vanadium$findFullChunk(int chunkX, int chunkZ, CallbackInfoReturnable<@Nullable LevelChunk> cir) {
        if (Thread.currentThread() == this.mainThread) {
            ChunkAccess chunk = ChunkLookup.find(
                    this.getVisibleChunkIfPresent(ChunkPos.pack(chunkX, chunkZ)), ChunkStatus.FULL);
            cir.setReturnValue(chunk instanceof LevelChunk full ? full : null);
        }
    }

    /** With the holder that vanilla has looked up already. */
    @Redirect(method = "hasChunk", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;chunkAbsent("
                    + "Lnet/minecraft/server/level/ChunkHolder;I)Z"))
    private boolean vanadium$lacksFullChunk(ServerChunkCache source, @Nullable ChunkHolder holder,
            int targetTicketLevel) {
        if (Thread.currentThread() != this.mainThread) {
            return this.chunkAbsent(holder, targetTicketLevel);
        }
        return ChunkLookup.find(holder, ChunkStatus.FULL) == null;
    }

    /**
     * Right before vanilla would wait. A callback of a chunk's load that reads a block in that chunk asks for it like
     * anybody who needs it, and would wait for its own end.
     */
    @Inject(method = "getChunk", cancellable = true, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;getChunkFutureMainThread("
                    + "IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private void vanadium$findInstallingChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
            CallbackInfoReturnable<@Nullable ChunkAccess> cir) {
        LevelChunk installing = status == ChunkStatus.FULL
                ? ChunkLookup.findInstalling(this.getVisibleChunkIfPresent(ChunkPos.pack(chunkX, chunkZ))) : null;
        if (installing != null) {
            cir.setReturnValue(installing);
        }
    }
}
