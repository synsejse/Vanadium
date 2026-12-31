package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.chunk.PlayerDistances;
import com.synsenetwork.vanadium.chunk.PlayerDistancesAccess;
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
 * Keeps the distances to the nearest player with {@link PlayerDistances} instead of the inherited graph propagation, in
 * a map that workers read without a lock: {@code hasPlayersNearby} is asked in every spawn attempt.
 */
@Mixin(DistanceManager.FixedPlayerDistanceChunkTracker.class)
public abstract class FixedPlayerDistanceChunkTrackerMixin extends ChunkTracker implements PlayerDistancesAccess {
    protected FixedPlayerDistanceChunkTrackerMixin(int levels, int expectedLevelSize, int expectedTotalSize) {
        super(levels, expectedLevelSize, expectedTotalSize);
    }

    @Shadow
    @Final
    @Mutable
    protected Long2ByteMap chunks;

    @Shadow
    @Final
    protected int maxDistance;

    @Unique
    private PlayerDistances vanadium$distances;

    /** Installed explicitly at constructor RETURN, copying vanilla's configured default level. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        ConcurrentLongByteMap replacement = new ConcurrentLongByteMap(false);
        replacement.defaultReturnValue(chunks.defaultReturnValue());
        chunks = replacement;
        vanadium$distances = new PlayerDistances(replacement, maxDistance, this::setLevel);
    }

    @Override
    public PlayerDistances vanadium$playerDistances() {
        return vanadium$distances;
    }

    @Override
    public void update(long chunk, int level, boolean onlyDecreased) {
        vanadium$distances.change(chunk);
    }

    /**
     * @author Vanadium
     * @reason The inherited graph is not used.
     */
    @Overwrite
    public void runAllUpdates() {
        if (vanadium$distances.getHasChanges()) vanadium$distances.update(chunk -> getLevelFromSource(chunk) == 0);
    }
}
