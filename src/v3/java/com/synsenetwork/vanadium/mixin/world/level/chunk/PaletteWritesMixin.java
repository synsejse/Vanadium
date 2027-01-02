package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla copies the palette and the packed entries of every section of a chunk that is saved, on the server thread,
 * though few sections change before the next save. Here a copy has the same ones until one side writes. Once they are
 * shared, nobody writes to them again: whoever wants to makes a copy of its own first. So no container has to know who
 * else has them, and they are freed with the last one.
 *
 * <p>The palette and the entries are always exchanged together, through vanilla's volatile field. Threads read blocks
 * without a lock, and an old palette may not have the ids of newer entries.
 *
 * <p>Copying a container is a use like writing to it. Only the thread that may write to it may copy it, but any number
 * of threads may copy one that nobody writes to. {@link SnapshotDetectorMixin} keeps the two apart.
 */
@Mixin(PalettedContainer.class)
public abstract class PaletteWritesMixin<T> {
    @Shadow
    private volatile PalettedContainer.Data<T> data;

    /**
     * Whether another container may have the same {@link #data}. Stays set if that one is gone, and after a packet was
     * read, which costs one copy at the next write. Needs no order of its own: the claim of each copy is released after
     * this is set, and a new container gets its data, through the volatile field, after this is set.
     */
    @Unique
    private boolean vanadium$shared;

    /** Only {@code copy} makes a container from another one. */
    @WrapOperation(method = "<init>(Lnet/minecraft/world/level/chunk/PalettedContainer;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;copy()"
                    + "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;"))
    private PalettedContainer.Data<T> vanadium$share(PalettedContainer.Data<T> found,
            Operation<PalettedContainer.Data<T>> original, @Local(argsOnly = true) PalettedContainer<T> source) {
        ((PaletteWritesMixin<?>) (Object) source).vanadium$shared = true;
        this.vanadium$shared = true;
        return found;
    }

    /**
     * The first read of the field in both methods that set a block, before the palette can get a new id. Checked and
     * unchecked writes both end here. A palette that grows was asked through one of them, so what {@code onResize}
     * finds is the container's own.
     */
    @ModifyExpressionValue(method = {"getAndSet(ILjava/lang/Object;)Ljava/lang/Object;",
            "set(ILjava/lang/Object;)V"}, require = 2, at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
            ordinal = 0, target = "Lnet/minecraft/world/level/chunk/PalettedContainer;data:"
                    + "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;"))
    private PalettedContainer.Data<T> vanadium$ownData(PalettedContainer.Data<T> found) {
        return this.vanadium$shared ? this.vanadium$takeOwnData(found) : found;
    }

    /**
     * What {@code read} would fill again if the width is the same. Without it vanilla reads every packet into new data,
     * and exchanges the field once the packet is complete. A copy of its own would not do here: that of a palette with
     * a single value is the same palette, which a packet gives another value.
     */
    @ModifyExpressionValue(method = "read", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
            target = "Lnet/minecraft/world/level/chunk/PalettedContainer;data:"
                    + "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;"))
    private PalettedContainer.@Nullable Data<T> vanadium$readIntoNewData(PalettedContainer.Data<T> found) {
        return null;
    }

    /** Apart from the check, which runs for every block that is set. */
    @Unique
    private PalettedContainer.Data<T> vanadium$takeOwnData(PalettedContainer.Data<T> found) {
        PalettedContainer.Data<T> own = found.copy();
        this.data = own;
        this.vanadium$shared = false;
        return own;
    }
}
