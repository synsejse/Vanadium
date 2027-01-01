package com.synsenetwork.vanadium.mixin.world.ticks;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.due.DueTicks;
import com.synsenetwork.vanadium.due.LevelTicksAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Queue;
import java.util.function.LongPredicate;

/** Vanilla looks at every chunk with scheduled ticks in each game tick, and keeps their order on the server thread. */
@Mixin(LevelTicks.class)
public abstract class LevelTicksMixin<T> implements LevelTicksAccess<T> {
    @Shadow
    @Final
    private LongPredicate tickCheck;

    @Shadow
    @Final
    private Long2ObjectMap<LevelChunkTicks<T>> allContainers;

    @Shadow
    @Final
    private Queue<ScheduledTick<T>> toRunThisTick;

    @Unique
    private @Nullable DueTicks<T> vanadium$due;

    @Override
    public Long2ObjectMap<LevelChunkTicks<T>> vanadium$containers() {
        return this.allContainers;
    }

    @Override
    public LongPredicate vanadium$tickCheck() {
        return this.tickCheck;
    }

    @Override
    public Queue<ScheduledTick<T>> vanadium$admitted() {
        return this.toRunThisTick;
    }

    @Override
    public void vanadium$setDue(@Nullable DueTicks<T> due) {
        this.vanadium$due = due;
    }

    @WrapMethod(method = "addContainer")
    private void vanadium$addColumn(ChunkPos pos, LevelChunkTicks<T> container, Operation<Void> original) {
        DueTicks<T> due = this.vanadium$due;
        if (due == null) {
            original.call(pos, container);
        } else {
            due.add(pos, container);
        }
    }

    @WrapMethod(method = "removeContainer")
    private void vanadium$removeColumn(ChunkPos pos, Operation<Void> original) {
        DueTicks<T> due = this.vanadium$due;
        if (due != null) {
            due.remove(pos);
        }
        original.call(pos);
    }

    @WrapMethod(method = "collectTicks")
    private void vanadium$collectDue(long currentTick, int maxTicksToProcess, ProfilerFiller profiler,
                                     Operation<Void> original) {
        DueTicks<T> due = this.vanadium$due;
        if (due == null) {
            original.call(currentTick, maxTicksToProcess, profiler);
        } else {
            due.collect(currentTick, maxTicksToProcess);
        }
    }
}
