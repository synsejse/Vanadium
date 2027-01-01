package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.action.ChunkChangesAccess;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Sends one chunk's changed blocks before the level's tick does, so that an acknowledgement can follow them. The chunk
 * stays in vanilla's list, which then finds nothing left to send, or only what changed since.
 */
@Mixin(ServerChunkCache.class)
public abstract class ReceiptUpdatesMixin implements ChunkChangesAccess {
    @Shadow
    protected abstract @Nullable ChunkHolder getVisibleChunkIfPresent(long key);

    @Override
    public void vanadium$sendChanges(int chunkX, int chunkZ) {
        ChunkHolder holder = this.getVisibleChunkIfPresent(ChunkPos.pack(chunkX, chunkZ));
        LevelChunk chunk = holder == null ? null : holder.getTickingChunk();
        if (chunk != null) {
            holder.broadcastChanges(chunk);
        }
    }
}
