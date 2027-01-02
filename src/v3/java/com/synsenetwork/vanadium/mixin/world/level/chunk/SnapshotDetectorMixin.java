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
 *
 * <p>Vanilla does not check {@code copy}. Here it marks the data of the original as shared
 * ({@link PaletteWritesMixin}), and a write at the same time could miss the mark and change the copy as well. So a copy
 * keeps every other use out while it is made. Any number of threads may copy together, and the owner may copy what it
 * has.
 */
@Mixin(PalettedContainer.class)
public abstract class SnapshotDetectorMixin {
    @Unique
    private static final VarHandle VANADIUM$OWNER = vanadium$findOwner();

    /**
     * The {@link Thread} that has the container, the number of threads that are copying it as an {@link Integer} from 1
     * on, or null while it is free. Only its thread takes itself out, and each copy only itself. The next one in sees
     * all that they wrote, as every change is a compare-and-set.
     */
    @Unique
    private volatile @Nullable Object vanadium$owner;

    /** In the class that this is mixed into, or in this one for the unit tests. */
    @Unique
    private static VarHandle vanadium$findOwner() {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        try {
            return lookup.findVarHandle(lookup.lookupClass(), "vanadium$owner", Object.class);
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

        Object found = VANADIUM$OWNER.compareAndExchange((Object) this, null, Thread.currentThread());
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

    /** Around all of the copy, because the original is marked inside. */
    @WrapOperation(method = "copy()Lnet/minecraft/world/level/chunk/PalettedContainer;", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/chunk/PalettedContainer;)"
                    + "Lnet/minecraft/world/level/chunk/PalettedContainer;"))
    private <V> PalettedContainer<V> vanadium$copyWithoutWriters(PalettedContainer<V> source,
            Operation<PalettedContainer<V>> original) {
        if (this.vanadium$owner == Thread.currentThread()) {
            return original.call(source);
        }

        this.vanadium$beginCopy();
        try {
            return original.call(source);
        } finally {
            this.vanadium$endCopy();
        }
    }

    /** Tries again only if another copy has begun or ended meanwhile. Allocates nothing for up to 127 of them. */
    @Unique
    private void vanadium$beginCopy() {
        Object found = this.vanadium$owner;
        while (true) {
            if (found instanceof Thread) {
                throw this.vanadium$collision(found);
            }

            Integer copies = found == null ? 1 : (Integer) found + 1;
            Object current = VANADIUM$OWNER.compareAndExchange((Object) this, found, copies);
            if (current == found) {
                return;
            }
            found = current;
        }
    }

    /** No thread can have the container before the last copy has ended. */
    @Unique
    private void vanadium$endCopy() {
        Object found = this.vanadium$owner;
        while (true) {
            int copies = (Integer) found;
            Integer left = copies == 1 ? null : Integer.valueOf(copies - 1);
            Object current = VANADIUM$OWNER.compareAndExchange((Object) this, found, left);
            if (current == found) {
                return;
            }
            found = current;
        }
    }

    /**
     * What the calling thread fails with. Changes nothing, as the owner may be back by now.
     *
     * @param found what was in {@link #vanadium$owner}, and not null
     */
    @Unique
    private IllegalStateException vanadium$collision(Object found) {
        Thread caller = Thread.currentThread();
        if (!(found instanceof Thread owner)) {
            return new IllegalStateException(Objects.toIdentityString(this) + " is being copied by " + found
                    + " thread(s), and " + caller.getName() + " asked for it");
        }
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
