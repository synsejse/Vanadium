package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ChunkGenerationTask;
import org.spongepowered.asm.mixin.Mixin;

/** A chunk's generation task gives its chunks back one thread at a time. */
@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskMixin {
    @WrapMethod(method = "releaseClaim")
    private synchronized void vanadium$releaseOneAtATime(Operation<Void> original) {
        original.call();
    }
}
