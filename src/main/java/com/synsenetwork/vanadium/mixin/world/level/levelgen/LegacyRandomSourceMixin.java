package com.synsenetwork.vanadium.mixin.world.level.levelgen;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Replaces blanket synchronization on {@link LegacyRandomSource} (every entity's {@code random} and any
 * {@code RandomSource.create()}) with a lock-free CAS loop identical to {@code ThreadSafeLegacyRandomSource},
 * keeping only {@link MarsagliaPolarGaussian} synchronized so {@code next*} never takes a monitor.
 */
@Mixin(LegacyRandomSource.class)
public abstract class LegacyRandomSourceMixin {
    @Shadow
    @Final
    private AtomicLong seed;

    @Shadow
    @Final
    private MarsagliaPolarGaussian gaussianSource;

    /**
     * @author Vanadium
     * @reason Atomic set without throwing {@code ThreadingDetector} on concurrent seed updates.
     */
    @Overwrite
    public void setSeed(long seed) {
        this.seed.set((seed ^ LegacyRandomSource.MULTIPLIER) & LegacyRandomSource.MODULUS_MASK);
        synchronized (this.gaussianSource) {
            this.gaussianSource.reset();
        }
    }

    /**
     * @author Vanadium
     * @reason Lock-free CAS loop instead of vanilla's single-try CAS + threading exception or blanket monitor.
     */
    @Overwrite
    public int next(int bits) {
        AtomicLong seed = this.seed;
        long current;
        long next;
        do {
            current = seed.get();
            next = (current * LegacyRandomSource.MULTIPLIER + LegacyRandomSource.INCREMENT)
                    & LegacyRandomSource.MODULUS_MASK;
        } while (!seed.compareAndSet(current, next));
        return (int) (next >>> (LegacyRandomSource.MODULUS_BITS - bits));
    }

    /** Guards {@link MarsagliaPolarGaussian}'s cached pair without synchronizing {@link #next(int)}. */
    @WrapMethod(method = "nextGaussian")
    private double vanadium$nextGaussian(Operation<Double> original) {
        synchronized (this.gaussianSource) {
            return original.call();
        }
    }
}
