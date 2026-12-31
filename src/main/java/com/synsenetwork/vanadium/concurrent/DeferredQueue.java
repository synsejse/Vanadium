package com.synsenetwork.vanadium.concurrent;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Items that wave tasks set aside for after the wave, kept in one list per thread, so adding takes no shared write.
 * Between waves one thread {@link #drain}s them all: inline when there are few, otherwise as a wave of slices.
 *
 * <p>Each {@link Local} is appended to only by its own thread, during a wave; {@link #drain} runs on the wave's caller
 * after the wave's barrier. The drain swaps every list for an empty spare before it applies anything, so items added
 * while a parallel round runs (by the round's own tasks) land in fresh lists and are applied in the next round.
 */
public final class DeferredQueue<T> {
    /** Items that one parallel task applies. */
    private static final int SLICE_SIZE = 32;

    /** Fewer items than this are applied inline: a wave costs more than it saves. */
    private static final int PARALLEL_FROM = 128;

    /** Parallel rounds only repeat when applying an item defers another; that is never expected to recur. */
    private static final int MAX_PARALLEL_ROUNDS = 4;

    /** One thread's list. */
    public static final class Local<T> {
        /** Null: never pruned (a caller's list, which may be used on any thread). */
        private final @Nullable Thread owner;
        private ArrayList<T> items = new ArrayList<>();
        private ArrayList<T> spare = new ArrayList<>();

        private Local(@Nullable Thread owner) {
            this.owner = owner;
        }

        /** Called only by the owning thread during a wave. */
        public void add(T item) {
            this.items.add(item);
        }
    }

    /** One task of a parallel round. */
    private record Slice<T>(List<T> items, int from, int to, Consumer<T> apply) implements Runnable {

        @Override
        public void run() {
            for (int i = this.from; i < this.to; i++) {
                this.apply.accept(this.items.get(i));
            }
        }
    }

    private final int sliceSize;
    private final int parallelFrom;
    private final CopyOnWriteArrayList<Local<T>> locals = new CopyOnWriteArrayList<>();
    private final List<ArrayList<T>> draining = new ArrayList<>();

    public DeferredQueue() {
        this(SLICE_SIZE, PARALLEL_FROM);
    }

    DeferredQueue(int sliceSize, int parallelFrom) {
        this.sliceSize = sliceSize;
        this.parallelFrom = parallelFrom;
    }

    /** A list for {@code owner}'s items. Rare: once per thread. */
    public Local<T> register(@Nullable Thread owner) {
        Local<T> local = new Local<>(owner);
        this.locals.add(local);
        return local;
    }

    /** Registered lists, those of finished threads that have not been pruned yet included; for tests. */
    int registered() {
        return this.locals.size();
    }

    /** Items added since the last drain; for tests, between waves only. */
    int pending() {
        int pending = 0;
        for (Local<T> local : this.locals) {
            pending += local.items.size();
        }
        return pending;
    }

    /**
     * Between waves, on the thread that ran the wave: applies every item added so far, and those added while applying.
     * Small rounds, and every round when {@code runWave} is null, apply inline with {@code inline}; larger ones run
     * {@code runWave} over slices that apply each item with {@code parallel}. After {@link #MAX_PARALLEL_ROUNDS}
     * parallel rounds the rest applies inline.
     *
     * @return the number of parallel rounds
     */
    public int drain(Consumer<T> inline, Consumer<T> parallel, @Nullable Consumer<List<Runnable>> runWave) {
        int rounds = 0;
        while (true) {
            int total = this.takeAll();
            if (total == 0) {
                return rounds;
            }

            try {
                if (runWave == null || total < this.parallelFrom || rounds >= MAX_PARALLEL_ROUNDS) {
                    for (List<T> items : this.draining) {
                        items.forEach(inline);
                    }
                } else {
                    rounds++;
                    runWave.accept(this.slice(parallel));
                }
            } finally {
                for (List<T> items : this.draining) {
                    items.clear();
                }
                this.draining.clear();
            }
        }
    }

    /** Moves every thread's items to {@link #draining}, leaving each an empty list. Returns how many they are. */
    private int takeAll() {
        int total = 0;
        for (Local<T> local : this.locals) {
            ArrayList<T> items = local.items;
            if (items.isEmpty()) {
                if (local.owner != null && !local.owner.isAlive()) {
                    this.locals.remove(local);
                }
                continue;
            }

            local.items = local.spare;
            local.spare = items;
            this.draining.add(items);
            total += items.size();
        }
        return total;
    }

    private List<Runnable> slice(Consumer<T> apply) {
        List<Runnable> slices = new ArrayList<>();
        for (List<T> items : this.draining) {
            for (int from = 0; from < items.size(); from += this.sliceSize) {
                slices.add(new Slice<>(items, from, Math.min(items.size(), from + this.sliceSize), apply));
            }
        }
        return slices;
    }
}
