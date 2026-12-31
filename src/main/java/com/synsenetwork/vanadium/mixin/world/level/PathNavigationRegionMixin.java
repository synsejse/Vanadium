package com.synsenetwork.vanadium.mixin.world.level;

import com.synsenetwork.vanadium.navigation.PathNavigationRegionAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hands out a region's chunks without making an {@code EmptyLevelChunk} for one that is missing, and keeps its level's
 * height, which a search asks for with every block.
 */
@Mixin(PathNavigationRegion.class)
public abstract class PathNavigationRegionMixin implements PathNavigationRegionAccess {
    @Shadow
    @Final
    protected int centerX;

    @Shadow
    @Final
    protected int centerZ;

    @Shadow
    @Final
    protected ChunkAccess[][] chunks;

    @Shadow
    @Final
    protected Level level;

    @Unique
    private int vanadium$minY;

    @Unique
    private int vanadium$maxY;

    @Unique
    private int vanadium$minSectionY;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$initBounds(Level level, BlockPos start, BlockPos end, CallbackInfo ci) {
        this.vanadium$minY = level.getMinY();
        this.vanadium$maxY = level.getMaxY();
        this.vanadium$minSectionY = level.getMinSectionY();
    }

    @Override
    public @Nullable ChunkAccess vanadium$getChunkOrNull(int chunkX, int chunkZ) {
        int xc = chunkX - this.centerX;
        if (xc < 0 || xc >= this.chunks.length) {
            return null;
        }

        ChunkAccess[] row = this.chunks[xc];
        int zc = chunkZ - this.centerZ;
        if (zc < 0 || zc >= row.length) {
            return null;
        }
        return row[zc];
    }

    @Override
    public int vanadium$minY() {
        return this.vanadium$minY;
    }

    @Override
    public int vanadium$maxY() {
        return this.vanadium$maxY;
    }

    @Override
    public int vanadium$minSectionY() {
        return this.vanadium$minSectionY;
    }
}
