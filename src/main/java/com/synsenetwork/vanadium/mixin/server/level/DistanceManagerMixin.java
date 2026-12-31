package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Every tick goes through all entity-ticking chunks. */
@Mixin(DistanceManager.class)
public abstract class DistanceManagerMixin {
    @Shadow
    @Final
    private SimulationChunkTracker simulationChunkTracker;

    /** Iterates the concurrent level map directly; vanilla's fastIterable converts every entry. */
    @WrapMethod(method = "forEachEntityTickingChunk")
    private void vanadium$forEachEntityTickingChunk(LongConsumer consumer, Operation<Void> original) {
        if (((SimulationChunkTrackerAccessor) this.simulationChunkTracker)
                .vanadium$chunks() instanceof ConcurrentLongByteMap chunks) {
            chunks.forEachEntry((key, level) -> {
                if (ChunkLevel.isEntityTicking(level)) {
                    consumer.accept(key);
                }
            });
        } else {
            original.call(consumer);
        }
    }
}
