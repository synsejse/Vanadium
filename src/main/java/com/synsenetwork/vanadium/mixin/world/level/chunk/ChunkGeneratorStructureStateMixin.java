package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * {@link ChunkGeneratorStructureState#ensureStructuresGenerated} lazily fills {@code placementsForStructure}
 * and {@code ringPositions} behind an unsynchronized boolean. Guard the one-time initialization so concurrent
 * async locate threads on a fresh dimension cannot race on it.
 */
@Mixin(ChunkGeneratorStructureState.class)
public abstract class ChunkGeneratorStructureStateMixin {
    @Unique
    private volatile boolean vanadium$generated;

    @WrapMethod(method = "ensureStructuresGenerated")
    private void vanadium$ensureStructuresGeneratedOnce(Operation<Void> original) {
        if (this.vanadium$generated) {
            return;
        }

        synchronized (this) {
            if (this.vanadium$generated) {
                return;
            }

            original.call();
            this.vanadium$generated = true;
        }
    }
}
