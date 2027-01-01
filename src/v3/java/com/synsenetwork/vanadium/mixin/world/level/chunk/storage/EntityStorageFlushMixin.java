package com.synsenetwork.vanadium.mixin.world.level.chunk.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Hands over the entities that were read also if a write has failed. Vanilla stops before that, and who saves the
 * entities of all chunks would wait for them without end.
 */
@Mixin(EntityStorage.class)
public abstract class EntityStorageFlushMixin {
    @Shadow
    @Final
    private ConsecutiveExecutor entityDeserializerQueue;

    @WrapMethod(method = "flush")
    private void vanadium$readAnyway(boolean flushStorage, Operation<Void> original) {
        try {
            original.call(flushStorage);
        } catch (RuntimeException e) {
            this.entityDeserializerQueue.runAll();
            throw e;
        }
    }
}
