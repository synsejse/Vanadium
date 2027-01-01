package com.synsenetwork.vanadium.due;

import net.minecraft.world.ticks.ScheduledTick;

import java.util.Queue;
import java.util.Set;

/** What {@link DueTicks} uses of vanilla's {@code LevelChunkTicks}. Server thread. */
public interface ChunkTicksAccess<T> {
    Queue<ScheduledTick<T>> vanadium$queue();

    void vanadium$setQueue(Queue<ScheduledTick<T>> queue);

    /** The ticks in the queue and those not unpacked yet, by position and type. */
    Set<ScheduledTick<?>> vanadium$positions();
}
