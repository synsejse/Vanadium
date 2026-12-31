package com.synsenetwork.vanadium.mixin.world.ticks;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.collections.ConcurrentLongLongMap;
import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap;
import com.synsenetwork.vanadium.stage.ScheduledTickAccess;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenCustomHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.BiConsumer;
import java.util.function.LongPredicate;

/**
 * Replaces blanket {@code SyncAllMixin} synchronization on {@code LevelTicks} with fine-grained concurrency:
 * {@code allContainers} and {@code nextTickForContainer} are concurrent maps so {@code schedule} and
 * {@code hasScheduledTick} take only the target chunk's {@code LevelChunkTicks} monitor; due ticks in a
 * parallel wave are claimed lock-free through {@link #vanadium$waveStates}; and {@code willTickThisTick}
 * reads a lazily built immutable wave index without taking the {@code LevelTicks} monitor.
 */
@Mixin(LevelTicks.class)
public abstract class LevelTicksMixin<T> implements ScheduledTickAccess<T> {
    @Unique
    private static final int VANADIUM$STATE_PENDING = 0;

    @Unique
    private static final int VANADIUM$STATE_CLAIMED = 1;

    @Unique
    private static final int VANADIUM$STATE_CANCELLED = 2;

    @Unique
    private static final int VANADIUM$INDEX_ABSENT = -1;

    @Unique
    private static final int VANADIUM$INDEX_MULTIPLE = -2;

    @Shadow
    @Final
    @Mutable
    private Long2ObjectMap<LevelChunkTicks<T>> allContainers;

    @Shadow
    @Final
    @Mutable
    private Long2LongMap nextTickForContainer;

    @Shadow
    @Final
    @Mutable
    private Queue<LevelChunkTicks<T>> containersToTick;

    @Shadow
    @Final
    private LongPredicate tickCheck;

    @Shadow
    @Final
    private Queue<ScheduledTick<T>> toRunThisTick;

    @Shadow
    @Final
    private List<ScheduledTick<T>> alreadyRunThisTick;

    @Shadow
    @Final
    private Set<ScheduledTick<?>> toRunThisTickSet;

    @Unique
    private final Object vanadium$waveIndexLock = new Object();

    @Unique
    private final ArrayList<ScheduledTick<T>> vanadium$waveTicks = new ArrayList<>();

    @Unique
    private volatile boolean vanadium$waveActive;

    @Unique
    private AtomicIntegerArray vanadium$waveStates = new AtomicIntegerArray(0);

    @Unique
    private volatile @Nullable Object2IntOpenCustomHashMap<ScheduledTick<?>> vanadium$waveIndex;

    @Shadow
    protected abstract void collectTicks(long time, int limit, ProfilerFiller profiler);

    @Shadow
    protected abstract void cleanupAfterTick();

    /** Installed explicitly: Mixin may drop shadow-field initializers once the class adds fields of its own. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.allContainers = new ConcurrentLongObjectMap<>();
        ConcurrentLongLongMap next = new ConcurrentLongLongMap();
        next.defaultReturnValue(this.nextTickForContainer.defaultReturnValue());
        this.nextTickForContainer = next;
        this.containersToTick = new PriorityQueue<>((a, b) -> ScheduledTick.DRAIN_ORDER.compare(a.peek(), b.peek()));
    }

    /**
     * What has been due for longest comes first, as within a chunk. Between chunks vanilla goes by priority alone: when
     * more is due than the limit allows, a chunk with ordinary ticks waits as long as others have any with a higher
     * one.
     */
    @ModifyExpressionValue(method = "drainFromCurrentContainer", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/ticks/ScheduledTick;INTRA_TICK_DRAIN_ORDER:Ljava/util/Comparator;"))
    private Comparator<ScheduledTick<?>> vanadium$drainOldestFirst(Comparator<ScheduledTick<?>> byPriority) {
        return ScheduledTick.DRAIN_ORDER;
    }

    @WrapMethod(method = "addContainer")
    private synchronized void vanadium$addContainer(ChunkPos pos, LevelChunkTicks<T> container,
                                                    Operation<Void> original) {
        original.call(pos, container);
    }

    @WrapMethod(method = "removeContainer")
    private synchronized void vanadium$removeContainer(ChunkPos pos, Operation<Void> original) {
        original.call(pos);
    }

    @WrapMethod(method = "tick")
    private synchronized void vanadium$serialTick(long time, int maxTicks, BiConsumer<BlockPos, T> ticker,
                                                  Operation<Void> original) {
        original.call(time, maxTicks, ticker);
    }

    @Override
    public synchronized List<ScheduledTick<T>> vanadium$collect(long time, int limit) {
        this.collectTicks(time, limit, Profiler.get());
        this.vanadium$waveTicks.clear();
        this.vanadium$waveTicks.addAll(this.toRunThisTick);
        int count = this.vanadium$waveTicks.size();
        if (count > 0) {
            if (this.vanadium$waveStates.length() < count) {
                this.vanadium$waveStates = new AtomicIntegerArray(Math.max(count,
                        this.vanadium$waveStates.length() * 2));
            }
            for (int i = 0; i < count; i++) {
                this.vanadium$waveStates.lazySet(i, VANADIUM$STATE_PENDING);
            }
        }
        this.vanadium$waveIndex = null;
        this.vanadium$waveActive = count > 0;
        return this.vanadium$waveTicks;
    }

    @Override
    public boolean vanadium$claim(int index) {
        return this.vanadium$waveStates.compareAndSet(index, VANADIUM$STATE_PENDING, VANADIUM$STATE_CLAIMED);
    }

    @Override
    public synchronized long vanadium$countDue(long time) {
        long due = 0;
        for (Long2LongMap.Entry next : this.nextTickForContainer.long2LongEntrySet()) {
            if (next.getLongValue() > time || !this.tickCheck.test(next.getLongKey())) {
                continue;
            }

            LevelChunkTicks<T> container = this.allContainers.get(next.getLongKey());
            if (container != null) {
                due += container.getAll().filter(tick -> tick.triggerTick() <= time).count();
            }
        }
        return due;
    }

    @WrapMethod(method = "willTickThisTick")
    private boolean vanadium$willTickThisTick(BlockPos pos, T type, Operation<Boolean> original) {
        if (!this.vanadium$waveActive) {
            synchronized (this) {
                return original.call(pos, type);
            }
        }
        Object2IntOpenCustomHashMap<ScheduledTick<?>> index = this.vanadium$waveIndex;
        if (index == null) {
            index = this.vanadium$buildWaveIndex();
        }
        ScheduledTick<?> probe = ScheduledTick.probe(type, pos);
        int slot = index.getInt(probe);
        if (slot >= 0) {
            return this.vanadium$waveStates.get(slot) == VANADIUM$STATE_PENDING;
        }
        if (slot == VANADIUM$INDEX_ABSENT) {
            return false;
        }

        // Multiple due ticks shared (pos, type) in this wave: scan for any still pending.
        int count = this.vanadium$waveTicks.size();
        for (int i = 0; i < count; i++) {
            if (this.vanadium$waveStates.get(i) == VANADIUM$STATE_PENDING
                    && ScheduledTick.UNIQUE_TICK_HASH.equals(this.vanadium$waveTicks.get(i), probe)) {
                return true;
            }
        }
        return false;
    }

    @Unique
    private Object2IntOpenCustomHashMap<ScheduledTick<?>> vanadium$buildWaveIndex() {
        synchronized (this.vanadium$waveIndexLock) {
            Object2IntOpenCustomHashMap<ScheduledTick<?>> existing = this.vanadium$waveIndex;
            if (existing != null) {
                return existing;
            }

            int count = this.vanadium$waveTicks.size();
            Object2IntOpenCustomHashMap<ScheduledTick<?>> built =
                    new Object2IntOpenCustomHashMap<>(count, ScheduledTick.UNIQUE_TICK_HASH);
            built.defaultReturnValue(VANADIUM$INDEX_ABSENT);
            for (int i = 0; i < count; i++) {
                ScheduledTick<T> tick = this.vanadium$waveTicks.get(i);
                int prev = built.put(tick, i);
                if (prev != VANADIUM$INDEX_ABSENT) {
                    built.put(tick, VANADIUM$INDEX_MULTIPLE);
                }
            }
            this.vanadium$waveIndex = built;
            return built;
        }
    }

    @WrapMethod(method = "clearArea")
    private synchronized void vanadium$clearArea(BoundingBox area, Operation<Void> original) {
        if (this.vanadium$waveActive) {
            int count = this.vanadium$waveTicks.size();
            for (int i = 0; i < count; i++) {
                if (area.isInside(this.vanadium$waveTicks.get(i).pos())) {
                    this.vanadium$waveStates.set(i, VANADIUM$STATE_CANCELLED);
                }
            }
        }
        original.call(area);
        this.toRunThisTickSet.removeIf(tick -> area.isInside(tick.pos()));
    }

    @Override
    public synchronized void vanadium$syncWaveLists() {
        if (!this.vanadium$waveActive) {
            return;
        }

        this.toRunThisTick.clear();
        this.alreadyRunThisTick.clear();
        this.toRunThisTickSet.clear();
        int count = this.vanadium$waveTicks.size();
        for (int i = 0; i < count; i++) {
            int state = this.vanadium$waveStates.get(i);
            if (state == VANADIUM$STATE_PENDING) {
                this.toRunThisTick.add(this.vanadium$waveTicks.get(i));
            } else if (state == VANADIUM$STATE_CLAIMED) {
                this.alreadyRunThisTick.add(this.vanadium$waveTicks.get(i));
            }
        }
    }

    @WrapMethod(method = "copyAreaFrom")
    @SuppressWarnings("unchecked")
    private void vanadium$copyAreaFrom(LevelTicks<T> source, BoundingBox area, Vec3i offset, Operation<Void> original) {
        if (source == (Object) this) {
            synchronized (this) {
                this.vanadium$syncWaveLists();
                original.call(source, area, offset);
            }
            return;
        }

        ((ScheduledTickAccess<T>) source).vanadium$syncWaveLists();
        synchronized (this) {
            original.call(source, area, offset);
        }
    }

    @Override
    public synchronized void vanadium$finish() {
        this.vanadium$waveActive = false;
        this.vanadium$waveTicks.clear();
        this.vanadium$waveIndex = null;
        this.cleanupAfterTick();
    }
}
