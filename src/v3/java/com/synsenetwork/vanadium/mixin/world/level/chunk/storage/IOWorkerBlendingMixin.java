package com.synsenetwork.vanadium.mixin.world.level.chunk.storage;

import com.synsenetwork.vanadium.blending.OldTerrain;
import com.synsenetwork.vanadium.blending.OldTerrainAccess;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Path;
import java.util.BitSet;
import java.util.concurrent.CompletableFuture;

/**
 * Vanilla keeps the old chunks of the last 1024 regions behind one lock and waits for those of any other. Its cache
 * stays empty here. {@link IOWorkerMixin} does the search, and closes this with the files.
 */
@Mixin(IOWorker.class)
public abstract class IOWorkerBlendingMixin implements OldTerrainAccess {
    @Unique
    private OldTerrain vanadium$oldTerrain;

    @Shadow
    private CompletableFuture<BitSet> createOldDataForRegion(int regionX, int regionZ) {
        throw new AssertionError();
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createOldTerrain(RegionStorageInfo info, Path dir, boolean sync, CallbackInfo ci) {
        this.vanadium$oldTerrain = new OldTerrain(this::createOldDataForRegion);
    }

    @Override
    public OldTerrain vanadium$oldTerrain() {
        return this.vanadium$oldTerrain;
    }

    /**
     * @author Vanadium
     * @reason the step that asks has waited already, and {@link OldTerrain} has its answer
     */
    @Overwrite
    public boolean isOldChunkAround(ChunkPos pos, int range) {
        return this.vanadium$oldTerrain.isAround(pos, range);
    }
}
