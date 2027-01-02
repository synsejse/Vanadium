package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.generation.TerrainStatesAccess;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;

/**
 * Vanilla gives every container, and every copy that a save makes, a semaphore and a lock to notice two threads in it.
 * The second thread waits there until the first one leaves, and only then do both fail. Here the container has one
 * reference to its owner. A second thread fails at once, with the names and the stacks of both.
 *
 * <p>It doesn't fail with vanilla's crash report, because making one asks the operating system about the hardware. That
 * starts other programs, and the worker would wait for them at every collision.
 *
 * <p>The owner goes on, because the second thread was turned away before it changed anything. Leaving the collision
 * for the owner could also fail a later use: the same thread may have left and come back since it was seen here.
 */
@Mixin(PalettedContainer.class)
public abstract class SnapshotDetectorMixin {
    @Unique
    private static final VarHandle VANADIUM$OWNER = vanadium$findOwner();

    /** The thread that has the container, or null while it is free. Only that thread takes itself out. */
    @Unique
    private volatile @Nullable Thread vanadium$owner;

    /** In the class that this is mixed into, or in this one for the unit tests. */
    @Unique
    private static VarHandle vanadium$findOwner() {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        try {
            return lookup.findVarHandle(lookup.lookupClass(), "vanadium$owner", Thread.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("The owner of a container not found", e);
        }
    }

    /** Only {@link #acquire} and {@link #release} would use it. */
    @WrapOperation(method = "<init>*", require = 3, at = @At(value = "NEW",
            target = "(Ljava/lang/String;)Lnet/minecraft/util/ThreadingDetector;"))
    private @Nullable ThreadingDetector vanadium$leaveOutDetector(String name,
            Operation<ThreadingDetector> original) {
        return null;
    }

    /**
     * @author Vanadium
     * @reason The container has no detector. Whoever owns it through {@link TerrainWrites} passes.
     */
    @Overwrite
    public void acquire() {
        TerrainWrites writes = ((TerrainStatesAccess) this).vanadium$terrainWrites();
        if (writes != null && writes.isCallers()) {
            return;
        }

        Thread found = (Thread) VANADIUM$OWNER.compareAndExchange((Object) this, null, Thread.currentThread());
        if (found != null) {
            throw this.vanadium$collision(found);
        }
    }

    /**
     * @author Vanadium
     * @reason Paired with {@link #acquire}.
     */
    @Overwrite
    public void release() {
        TerrainWrites writes = ((TerrainStatesAccess) this).vanadium$terrainWrites();
        if (writes != null && writes.isCallers()) {
            return;
        }

        if (!VANADIUM$OWNER.compareAndSet((Object) this, Thread.currentThread(), null)) {
            throw new IllegalStateException("this thread does not have the container");
        }
    }

    /** What the calling thread fails with, which found this owner. Changes nothing, as the owner may be back by now. */
    @Unique
    private IllegalStateException vanadium$collision(Thread owner) {
        Thread caller = Thread.currentThread();
        if (owner == caller) {
            // Vanilla would wait for itself forever.
            return new IllegalStateException("this thread has the container already");
        }

        // Taken just after the collision, so the owner may have gone on by then, or ended and have no stack.
        IllegalStateException ownersStack = new IllegalStateException("the stack of " + owner.getName());
        ownersStack.setStackTrace(owner.getStackTrace());
        return new IllegalStateException(Objects.toIdentityString(this) + " belongs to " + owner.getName() + ", and "
                + caller.getName() + " asked for it", ownersStack);
    }
}
