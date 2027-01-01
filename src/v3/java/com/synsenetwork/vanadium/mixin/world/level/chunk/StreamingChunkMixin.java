package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.streaming.LevelChunkStream;
import com.synsenetwork.vanadium.streaming.StreamingChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Holds the chunk's {@link LevelChunkStream}, which must not outlive this very chunk. */
@Mixin(LevelChunk.class)
public abstract class StreamingChunkMixin implements StreamingChunkAccess {
    @Unique
    private @Nullable LevelChunkStream vanadium$stream;

    @Override
    public @Nullable LevelChunkStream vanadium$stream() {
        return this.vanadium$stream;
    }

    @Override
    public void vanadium$setStream(LevelChunkStream stream) {
        this.vanadium$stream = stream;
    }
}
