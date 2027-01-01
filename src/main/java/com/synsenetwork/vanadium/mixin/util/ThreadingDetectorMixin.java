package com.synsenetwork.vanadium.mixin.util;

import net.minecraft.util.ThreadingDetector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Vanilla's detector (every {@code PalettedContainer} has one) exists only to crash when two threads enter at once,
 * assuming a single server thread. Making {@code checkAndLock} and {@code checkAndUnlock} no-ops lets parallel
 * workers share containers without allocating a second {@code Semaphore} per container or taking
 * {@code stackTraceLock} and a semaphore permit on every container read/write.
 */
@Mixin(ThreadingDetector.class)
public abstract class ThreadingDetectorMixin {
    /**
     * @author Vanadium
     * @reason Parallel workers legitimately access paletted containers concurrently; single-thread detection does not
     * apply.
     */
    @Overwrite
    public void checkAndLock() {
    }

    /**
     * @author Vanadium
     * @reason Paired no-op with {@link #checkAndLock()}.
     */
    @Overwrite
    public void checkAndUnlock() {
    }
}
