package com.synsenetwork.vanadium.mixin.world.level.chunk.storage;

import com.synsenetwork.vanadium.blending.OldTerrainAccess;
import com.synsenetwork.vanadium.save.SaveLimitAccess;
import com.synsenetwork.vanadium.storage.ChunkFiles;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Vanilla does everything for one kind of a level's chunk data in a single queue, where a slow operation on one region
 * file delays all others. Here each file has its own. Vanilla's queue and storage stay unused: they have no thread and
 * open no file. {@link IOWorkerBlendingMixin} keeps what the search for old chunks finds.
 */
@Mixin(IOWorker.class)
public abstract class IOWorkerMixin implements SaveLimitAccess {
    @Shadow
    @Final
    private static Logger LOGGER;

    @Unique
    private ChunkFiles vanadium$files;

    @Shadow
    private boolean isOldChunk(CompoundTag tag) {
        throw new AssertionError();
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createFiles(RegionStorageInfo info, Path dir, boolean sync, CallbackInfo ci) {
        this.vanadium$files = new ChunkFiles(info, dir, sync);
    }

    /**
     * @author Vanadium
     * @reason each file has a queue of its own in {@link ChunkFiles}
     */
    @Overwrite
    public CompletableFuture<Void> store(ChunkPos pos, Supplier<CompoundTag> supplier) {
        return this.vanadium$files.store(pos, supplier);
    }

    /**
     * @author Vanadium
     * @reason each file has a queue of its own in {@link ChunkFiles}
     */
    @Overwrite
    public CompletableFuture<Optional<CompoundTag>> loadAsync(ChunkPos pos) {
        return this.vanadium$files.read(pos);
    }

    /**
     * @author Vanadium
     * @reason each file has a queue of its own in {@link ChunkFiles}
     */
    @Overwrite
    public CompletableFuture<Void> scanChunk(ChunkPos pos, StreamTagVisitor visitor) {
        return this.vanadium$files.scan(pos, visitor);
    }

    /**
     * @author Vanadium
     * @reason each file has a queue of its own in {@link ChunkFiles}
     */
    @Overwrite
    public CompletableFuture<Void> synchronize(boolean flush) {
        return this.vanadium$files.synchronize(flush);
    }

    /**
     * @author Vanadium
     * @reason vanilla keeps a background thread waiting for each of the region's 1024 chunks in turn
     */
    @Overwrite
    private CompletableFuture<BitSet> createOldDataForRegion(int regionX, int regionZ) {
        return this.vanadium$files.findOldChunks(regionX, regionZ, this::isOldChunk);
    }

    /**
     * @author Vanadium
     * @reason vanilla's storage has no files to close
     */
    @Overwrite
    public void close() throws IOException {
        ((OldTerrainAccess) this).vanadium$oldTerrain().close();
        try {
            this.vanadium$files.close();
        } catch (IOException e) {
            // As in vanilla: if this threw, the level would not close its other storages.
            LOGGER.error("Failed to close storage", e);
        }
    }

    @Override
    public void vanadium$onTooManyKept(Consumer<String> stop) {
        this.vanadium$files.onSaturated(() -> stop.accept("more than " + ChunkFiles.MAX_UNWRITTEN
                + " chunks could not be written to " + this.vanadium$files));
    }
}
