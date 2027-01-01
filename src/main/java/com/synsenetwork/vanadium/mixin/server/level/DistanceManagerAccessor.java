package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The simulation distance's tracker, whose levels {@code ChunkStage} reads. */
@Mixin(DistanceManager.class)
public interface DistanceManagerAccessor {
    @Accessor("simulationChunkTracker")
    SimulationChunkTracker vanadium$simulationChunkTracker();
}
