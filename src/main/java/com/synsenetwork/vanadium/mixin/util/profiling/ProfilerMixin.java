package com.synsenetwork.vanadium.mixin.util.profiling;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Entity code asks for the profiler several times per mob per tick. While the server's tick profiler
 * is active, vanilla resolves it through a thread-local on every call; Vanadium's workers never have a
 * profiler of their own, so they get the default filler directly.
 */
@Mixin(Profiler.class)
public abstract class ProfilerMixin {
    @Shadow
    private static ProfilerFiller getDefaultFiller() {
        throw new AssertionError();
    }

    /**
     * A wrap, not an early cancellable inject: that would allocate a {@code CallbackInfoReturnable} on every call,
     * worker or not, and this runs several times per mob per tick. The wrapped method is static, so its
     * {@code Operation} captures nothing and is one shared instance (checked in the transformed 26.3 class).
     */
    @WrapMethod(method = "get")
    private static ProfilerFiller vanadium$get(Operation<ProfilerFiller> original) {
        if (CurrentWave.isWorkerThread()) {
            return getDefaultFiller();
        }
        return original.call();
    }
}
