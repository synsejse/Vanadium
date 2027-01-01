package com.synsenetwork.vanadium.mixin.world.ticks;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.due.ChunkTicksAccess;
import com.synsenetwork.vanadium.due.DueColumn;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.function.Predicate;

/** A loaded chunk's queue is a {@link DueColumn}, which turns put in order. */
@Mixin(LevelChunkTicks.class)
public abstract class LevelChunkTicksMixin<T> implements ChunkTicksAccess<T> {
    @Shadow
    @Final
    @Mutable
    private Queue<ScheduledTick<T>> tickQueue;

    @Shadow
    @Final
    private Set<ScheduledTick<?>> ticksPerPosition;

    @Override
    public Queue<ScheduledTick<T>> vanadium$queue() {
        return this.tickQueue;
    }

    @Override
    public void vanadium$setQueue(Queue<ScheduledTick<T>> queue) {
        this.tickQueue = queue;
    }

    @Override
    public Set<ScheduledTick<?>> vanadium$positions() {
        return this.ticksPerPosition;
    }

    /** Vanilla removes through the iterator, which a {@link DueColumn} doesn't support. */
    @WrapMethod(method = "removeIf")
    private void vanadium$removeIf(Predicate<ScheduledTick<T>> test, Operation<Void> original) {
        if (this.tickQueue instanceof DueColumn<T> column) {
            column.removeScheduled(test);
        } else {
            original.call(test);
        }
    }

    /** Vanilla forgets the ticks that are due and have not run if something saves the chunk in between. */
    @WrapMethod(method = "pack")
    private List<SavedTick<T>> vanadium$pack(long currentTick, Operation<List<SavedTick<T>>> original) {
        List<SavedTick<T>> packed = original.call(currentTick);
        if (this.tickQueue instanceof DueColumn<T> column) {
            column.packAdmitted(packed, currentTick);
        }
        return packed;
    }
}
