package com.synsenetwork.vanadium.due;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.function.LongPredicate;

/** What {@link DueTicks} uses of vanilla's {@code LevelTicks}. Server thread. */
public interface LevelTicksAccess<T> {
    /** By packed chunk position. */
    Long2ObjectMap<LevelChunkTicks<T>> vanadium$containers();

    /** Whether scheduled ticks run in a chunk, by its packed position. */
    LongPredicate vanadium$tickCheck();

    /** The ticks that vanilla runs next. Empty except while it does. */
    Queue<ScheduledTick<T>> vanadium$admitted();

    /** What finds the due ticks from now on; null for vanilla itself. */
    void vanadium$setDue(@Nullable DueTicks<T> due);
}
