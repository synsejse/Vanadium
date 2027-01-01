package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.chunk.NearestPlayerDistances;
import com.synsenetwork.vanadium.chunk.NearestPlayerDistancesAccess;
import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import net.minecraft.server.level.ChunkTracker;
import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the distances to the nearest player with {@link NearestPlayerDistances} instead of the inherited graph
 * propagation, in a map that workers read without a lock: {@code hasPlayersNearby} is asked in every spawn attempt.
 */
@Mixin(DistanceManager.FixedPlayerDistanceChunkTracker.class)
public abstract class FixedPlayerDistanceChunkTrackerMixin extends ChunkTracker
        implements NearestPlayerDistancesAccess {
    @Shadow
    @Final
    @Mutable
    protected Long2ByteMap chunks;

    @Shadow
    @Final
    protected int maxDistance;

    @Unique
    private NearestPlayerDistances vanadium$distances;

    protected FixedPlayerDistanceChunkTrackerMixin(int levels, int expectedLevelSize, int expectedTotalSize) {
        super(levels, expectedLevelSize, expectedTotalSize);
    }

    /** Installed explicitly at constructor RETURN, copying vanilla's configured default level. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        ConcurrentLongByteMap replacement = new ConcurrentLongByteMap();
        replacement.defaultReturnValue(this.chunks.defaultReturnValue());
        this.chunks = replacement;
        this.vanadium$distances = new NearestPlayerDistances(replacement, this.maxDistance, this::setLevel);
    }

    @Override
    public NearestPlayerDistances vanadium$nearestPlayerDistances() {
        return this.vanadium$distances;
    }

    @Override
    public void update(long chunk, int level, boolean onlyDecreased) {
        this.vanadium$distances.change(chunk);
    }

    /**
     * @author Vanadium
     * @reason The inherited graph is not used.
     */
    @Overwrite
    public void runAllUpdates() {
        if (this.vanadium$distances.hasChanges()) {
            this.vanadium$distances.update(chunk -> this.getLevelFromSource(chunk) == 0);
        }
    }
}
