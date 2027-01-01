package com.synsenetwork.vanadium.blending;

import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Which chunks in the files of one storage are from an older version, so that new terrain next to them is blended.
 * A region is searched when a chunk near it is generated. Whoever needs several regions, or the same one as others,
 * waits for all of them in one future, and no thread does.
 *
 * <p>A step keeps the regions that it waits for, and has its answer before it runs. So it doesn't matter to it if they
 * are forgotten meanwhile: whoever comes later has them searched again. Any thread.
 */
public final class OldTerrain implements AutoCloseable {
    /** Looks through one region without making the caller wait. */
    @FunctionalInterface
    public interface Search {
        /** @return the indices {@code z * 32 + x} within the region. Nobody may change them once it is done */
        CompletableFuture<BitSet> start(int regionX, int regionZ);
    }

    /** @param old its old chunks, by their index, once the search has ended */
    private record Region(int x, int z, CompletableFuture<BitSet> old) {
        private long key() {
            return ChunkPos.pack(this.x, this.z);
        }

        /** Only once the search has succeeded. */
        private boolean isOldAround(ChunkPos pos, int range) {
            BitSet found = this.old.resultNow();
            int centerX = pos.x() - this.x * ChunkPos.REGION_SIZE;
            int centerZ = pos.z() - this.z * ChunkPos.REGION_SIZE;
            int firstX = Math.max(centerX - range, 0);
            int lastX = Math.min(centerX + range, ChunkPos.REGION_SIZE - 1);
            int lastZ = Math.min(centerZ + range, ChunkPos.REGION_SIZE - 1);
            for (int z = Math.max(centerZ - range, 0); z <= lastZ; z++) {
                int row = z * ChunkPos.REGION_SIZE;
                int next = found.nextSetBit(row + firstX);
                if (next >= 0 && next <= row + lastX) {
                    return true;
                }
            }
            return false;
        }
    }

    /** What a running step may ask, and the answer. */
    private record Answer(ChunkPos pos, int range, boolean isOld) {
    }

    /** As many searched regions as Minecraft remembers. */
    static final int MAX_REGIONS = 1024;

    /** Shared by the regions without old chunks, which are most. Nobody changes it. */
    private static final BitSet NONE = new BitSet(0);

    private final Search search;

    /** By packed position. A search that failed is removed before anybody hears of it. */
    private final Map<Long, Region> regions = new ConcurrentHashMap<>();

    /** Those whose search has succeeded, oldest first. Only they are forgotten, so none is searched twice at once. */
    private final Queue<Region> searched = new ConcurrentLinkedQueue<>();
    private final AtomicInteger searchedCount = new AtomicInteger();

    /** What {@link #whenKnown} returned for steps that haven't begun. Who removes one runs its step or cancels it. */
    private final Set<CompletableFuture<?>> waiting = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /** Bound while a step runs, on its thread. */
    private final ScopedValue<Answer> answer = ScopedValue.newInstance();

    public OldTerrain(Search search) {
        this.search = search;
    }

    /**
     * Runs a step that may ask {@link #isAround} for the same place, on its own thread and before it returns. Does it
     * at once if all regions have been searched already.
     *
     * @param range    in chunks, in each direction
     * @param resume submits the step to its chunk's dispatcher. It may drop it only if this is closed as well
     * @return what the step returns. It is cancelled if this is closed before the step begins. It fails without running
     *         the step if a region could not be searched, because terrain without blending would leave a cliff for
     *         good. Nothing is tried again for this step, but the next one has the region searched again
     */
    public <T> CompletableFuture<T> whenKnown(ChunkPos pos, int range, Consumer<Runnable> resume,
            Supplier<CompletableFuture<T>> step) {
        List<Region> around = this.regionsAround(pos, range);
        if (around.stream().allMatch(region -> region.old.state() == Future.State.SUCCESS)) {
            return this.runStep(pos, range, around, step);
        }

        CompletableFuture<T> result = new CompletableFuture<>();
        this.waiting.add(result);
        // Asked after it is among them: either this sees the close, or the close sees the step.
        if (this.closed) {
            this.cancelWaiting();
            return result;
        }

        CompletableFuture<Void> dispatched = new CompletableFuture<>();
        dispatched.thenCompose(_ -> {
            if (!this.waiting.remove(result)) {
                return result;
            }
            return this.runStep(pos, range, around, step);
        }).whenComplete((value, failure) -> {
            this.waiting.remove(result);
            if (failure == null) {
                result.complete(value);
            } else {
                result.completeExceptionally(failure);
            }
        });

        CompletableFuture.allOf(around.stream().map(Region::old).toArray(CompletableFuture<?>[]::new))
                .whenComplete((_, failure) -> {
                    try {
                        resume.accept(() -> {
                            if (failure == null) {
                                dispatched.complete(null);
                            } else {
                                dispatched.completeExceptionally(new IllegalStateException("the chunks around " + pos
                                        + " could not be searched for old terrain", failure));
                            }
                        });
                    } catch (Throwable t) {
                        dispatched.completeExceptionally(t);
                    }
                });
        return result;
    }

    /**
     * Whether there is an old chunk in the square around this one. Never waits.
     *
     * @param range in chunks, in each direction
     * @throws IllegalStateException outside of a step that {@link #whenKnown} runs for the same place
     */
    public boolean isAround(ChunkPos pos, int range) {
        Answer known = this.answer.isBound() ? this.answer.get() : null;
        if (known == null || !known.pos.equals(pos) || known.range != range) {
            throw new IllegalStateException("old terrain within " + range + " chunks of " + pos
                    + " was asked for by a step that didn't wait for it");
        }
        return known.isOld;
    }

    /** Cancels the steps that haven't begun, and all that would have to wait later. Calling it again does nothing. */
    @Override
    public void close() {
        this.closed = true;
        this.cancelWaiting();
    }

    private void cancelWaiting() {
        for (CompletableFuture<?> step : this.waiting) {
            if (this.waiting.remove(step)) {
                step.cancel(false);
            }
        }
    }

    private <T> CompletableFuture<T> runStep(ChunkPos pos, int range, List<Region> around,
            Supplier<CompletableFuture<T>> step) {
        boolean isOld = around.stream().anyMatch(region -> region.isOldAround(pos, range));
        return ScopedValue.where(this.answer, new Answer(pos, range, isOld)).call(step::get);
    }

    /** Begins the searches that nobody has begun yet. */
    private List<Region> regionsAround(ChunkPos pos, int range) {
        List<Region> around = new ArrayList<>();
        int maxX = Math.floorDiv(pos.x() + range, ChunkPos.REGION_SIZE);
        int maxZ = Math.floorDiv(pos.z() + range, ChunkPos.REGION_SIZE);
        for (int x = Math.floorDiv(pos.x() - range, ChunkPos.REGION_SIZE); x <= maxX; x++) {
            for (int z = Math.floorDiv(pos.z() - range, ChunkPos.REGION_SIZE); z <= maxZ; z++) {
                around.add(this.region(x, z));
            }
        }
        return around;
    }

    private Region region(int x, int z) {
        Region known = this.regions.get(ChunkPos.pack(x, z));
        if (known != null) {
            return known;
        }

        // The search begins outside of the map, whose lock others may need.
        Region created = new Region(x, z, new CompletableFuture<>());
        Region first = this.regions.putIfAbsent(created.key(), created);
        if (first != null) {
            return first;
        }

        try {
            this.search.start(x, z).whenComplete((old, failure) -> {
                if (failure == null) {
                    this.forgetOldest(created);
                    created.old.complete(old.isEmpty() ? NONE : old);
                } else {
                    this.fail(created, failure);
                }
            });
        } catch (Throwable t) {
            // Others may wait for it already.
            this.fail(created, t);
        }
        return created;
    }

    /** Makes room for a region whose search has succeeded. */
    private void forgetOldest(Region added) {
        this.searched.add(added);
        if (this.searchedCount.incrementAndGet() <= MAX_REGIONS) {
            return;
        }

        Region oldest = this.searched.poll();
        if (oldest != null) {
            this.searchedCount.decrementAndGet();
            this.regions.remove(oldest.key(), oldest);
        }
    }

    private void fail(Region region, Throwable failure) {
        this.regions.remove(region.key(), region);
        region.old.completeExceptionally(failure);
    }
}
