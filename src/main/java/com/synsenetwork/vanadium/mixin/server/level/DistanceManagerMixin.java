package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import com.synsenetwork.vanadium.collections.ConcurrentLongSet;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Workers change tickets and futures, and every tick goes through all entity-ticking chunks. */
@Mixin(DistanceManager.class)
public abstract class DistanceManagerMixin {
    @Shadow
    @Final
    @Mutable
    Set<ChunkHolder> chunksToUpdateFutures;

    @Shadow
    @Final
    @Mutable
    LongSet ticketsToRelease;

    @Shadow
    @Final
    private SimulationChunkTracker simulationChunkTracker;

    /** Installed explicitly: Mixin may drop shadow-field initializers once the class adds fields of its own. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.chunksToUpdateFutures = Collections.newSetFromMap(new ConcurrentHashMap<>());
        this.ticketsToRelease = new ConcurrentLongSet();
    }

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
