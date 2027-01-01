package com.synsenetwork.vanadium.due;

import com.synsenetwork.vanadium.turn.TurnPool;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

import java.util.PriorityQueue;
import java.util.Queue;

/**
 * Lets {@link DueQueues} find the due ticks of one {@link LevelTicks}, in place of vanilla's look at every chunk. Each
 * loaded chunk's container gets a {@link DueColumn} as its queue. The containers stay vanilla's otherwise, and with
 * them the answers to who is scheduled, and the saves. Vanilla also still runs the ticks, after it has checked that
 * the block or fluid is still there.
 *
 * <p>Server thread, except {@link #progress}.
 */
public final class DueTicks<T> implements AutoCloseable {
    private final LevelTicks<T> ticks;
    private final LevelTicksAccess<T> access;
    private final Long2ObjectMap<LevelChunkTicks<T>> containers;
    private final Queue<ScheduledTick<T>> admitted;
    private final DueQueues<T> queues;
    private boolean closed;

    /** Takes over the chunks that are loaded already. */
    public DueTicks(LevelTicks<T> ticks, TurnPool turns) {
        this.ticks = ticks;
        this.access = access(ticks);
        this.containers = this.access.vanadium$containers();
        this.admitted = this.access.vanadium$admitted();
        this.queues = new DueQueues<>(turns, this.access.vanadium$tickCheck(), this.admitted);
        for (Long2ObjectMap.Entry<LevelChunkTicks<T>> entry : this.containers.long2ObjectEntrySet()) {
            this.attach(entry.getLongKey(), entry.getValue());
        }
        this.access.vanadium$setDue(this);
    }

    /** The mixins add the interfaces after compilation, with the same type parameter. */
    @SuppressWarnings("unchecked")
    private static <T> LevelTicksAccess<T> access(LevelTicks<T> ticks) {
        return (LevelTicksAccess<T>) ticks;
    }

    @SuppressWarnings("unchecked")
    private static <T> ChunkTicksAccess<T> access(LevelChunkTicks<T> container) {
        return (ChunkTicksAccess<T>) container;
    }

    /** In place of {@link LevelTicks#addContainer}. A chunk that is revived comes with the container it had. */
    public void add(ChunkPos pos, LevelChunkTicks<T> container) {
        LevelChunkTicks<T> previous = this.containers.put(pos.pack(), container);
        if (previous == container) {
            return;
        }

        if (previous != null) {
            this.detach(previous);
        }
        this.attach(pos.pack(), container);
    }

    /**
     * Before {@link LevelTicks#removeContainer}, when a chunk has been saved and goes. That save has the ticks that
     * were admitted and have not run, so they don't run any more.
     */
    public void remove(ChunkPos pos) {
        long key = pos.pack();
        LevelChunkTicks<T> container = this.containers.get(key);
        if (container != null) {
            this.detach(container);
            this.admitted.removeIf(tick -> ChunkPos.pack(tick.pos()) == key);
        }
    }

    private void attach(long key, LevelChunkTicks<T> container) {
        ChunkTicksAccess<T> chunk = access(container);
        DueColumn<T> column = this.queues.column(key, chunk.vanadium$positions());
        column.addAll(chunk.vanadium$queue());
        chunk.vanadium$setQueue(column);
        // Vanilla's would look for the container's next tick at each arrival.
        container.setOnTickAdded(null);
    }

    /** Gives the container a queue as vanilla makes it, with the same ticks. */
    private void detach(LevelChunkTicks<T> container) {
        ChunkTicksAccess<T> chunk = access(container);
        Queue<ScheduledTick<T>> column = chunk.vanadium$queue();
        Queue<ScheduledTick<T>> queue = new PriorityQueue<>(ScheduledTick.DRAIN_ORDER);
        queue.addAll(column);
        column.clear();
        chunk.vanadium$setQueue(queue);
    }

    /** In place of vanilla's search for the ticks that are due. */
    public void collect(long gameTime, int limit) {
        this.queues.collect(gameTime, limit);
    }

    /** At the end of each tick of the level, so that the turns have the time until the next one. */
    void endTick() {
        this.queues.seal();
    }

    /** Any thread. */
    public DueProgress progress() {
        return this.queues.progress();
    }

    /**
     * Hands everything back to vanilla, before the level is saved for the last time. Ticks that were admitted and have
     * not run, because a callback failed, are scheduled again. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;

        for (LevelChunkTicks<T> container : this.containers.values()) {
            this.detach(container);
        }
        for (ScheduledTick<T> tick : this.admitted) {
            this.giveBack(tick);
        }
        this.admitted.clear();
        this.access.vanadium$setDue(null);

        // Vanilla notes for each chunk when its next tick is due. It puts the containers where they are already.
        for (long key : this.containers.keySet().toLongArray()) {
            this.ticks.addContainer(ChunkPos.unpack(key), this.containers.get(key));
        }
    }

    private void giveBack(ScheduledTick<T> tick) {
        LevelChunkTicks<T> container = this.containers.get(ChunkPos.pack(tick.pos()));
        if (container == null) {
            return;
        }

        // Not through the container, which would refuse it if the block has been scheduled again.
        ChunkTicksAccess<T> chunk = access(container);
        chunk.vanadium$positions().add(tick);
        chunk.vanadium$queue().add(tick);
    }
}
