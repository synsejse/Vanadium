package com.synsenetwork.vanadium.publication;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Divides what is published into save generations, so that a save has either all changes of a plan or none, and no
 * change without those it was based on. A publisher announces the generation it commits in. A cut begins the next
 * generation and has to wait for those that still announce the old one, while everyone else goes on.
 *
 * <p>One cut at a time, from {@link #begin} to {@link Cut#finish}.
 */
public final class SaveCuts {
    static final long FIRST_GENERATION = 0;
    private static final long IDLE = -1;

    /** Longs between two publishers' announcements, which keeps them two cache lines apart. */
    private static final int STRIDE = 16;

    private final List<Publisher> publishers;
    private final StepGate gate;

    /** The generation that each publisher is committing in, or {@link #IDLE}. */
    private final AtomicLongArray announcements;
    private volatile long generation = FIRST_GENERATION;

    /** Whether there is a cut that has not finished. */
    private final AtomicBoolean cutting = new AtomicBoolean();

    /** The cut that waits for publishers, or null. */
    private final AtomicReference<@Nullable Cut> draining = new AtomicReference<>();

    /** The world of the saved kinds as of the latest cut, without what is absent. Belongs to the open cut. */
    private final Map<SlotKey<?>, Image<?>> world = new HashMap<>();

    /** Changes of earlier cuts that are in no file yet. Belongs to the open cut. */
    private Map<SlotKey<?>, Image<?>> unwritten = new HashMap<>();

    /** Why nothing can be published or saved any more, or null. */
    private volatile @Nullable String failure;

    /** @param publishers all there are, complete before the first publication */
    SaveCuts(List<Publisher> publishers, int count, StepGate gate) {
        this.publishers = publishers;
        this.gate = gate;
        this.announcements = new AtomicLongArray((count + 1) * STRIDE);
        for (int i = 0; i < count; i++) {
            this.announcements.set(slotOf(i), IDLE);
        }
    }

    /**
     * Ends the current generation. What is committed from now on belongs to the next cut.
     *
     * @param gameTime    the time that the cut is saved with, sampled right before
     * @param whenDrained called once, when {@link Cut#seal} can be: by this thread or by the last publisher that the
     *                    cut waited for, so it only hands the cut to the thread that saves. If it throws, nothing can
     *                    be published any more.
     * @throws IllegalStateException if the cut before has not finished
     */
    public Cut begin(long gameTime, Consumer<Cut> whenDrained) {
        this.checkIntact();
        if (!this.cutting.compareAndSet(false, true)) {
            throw new IllegalStateException("the save cut before has not finished");
        }

        Cut cut = new Cut(this.generation, gameTime, whenDrained);
        // First the generation: a publisher that finds the cut may drain it, and then nobody may begin in the old one.
        // Whoever withdraws before it can find the cut is gone by the time that this thread looks.
        this.generation = cut.generation + 1;
        this.gate.pass(StepGate.CUT, StepGate.Step.GENERATION_ENDED);
        this.draining.set(cut);
        cut.checkDrained();
        return cut;
    }

    /** The generation in which changes are committed. */
    public long generation() {
        return this.generation;
    }

    /**
     * Keeps a cut of this generation waiting until {@link #withdraw}. False if the generation is over: a cut may have
     * looked before the announcement, so the publisher must not commit in it. It withdraws in both cases.
     */
    boolean announce(int publisher, long generation) {
        this.announcements.set(slotOf(publisher), generation);
        return this.generation == generation;
    }

    void withdraw(int publisher, long generation) {
        this.announcements.set(slotOf(publisher), IDLE);
        Cut cut = this.draining.get();
        if (cut != null && cut.generation == generation) {
            cut.checkDrained();
        }
    }

    /** Ends all publishing: what is in memory no longer has a consistent save. The first reason stays. */
    void fail(String reason) {
        if (this.failure == null) {
            this.failure = reason;
        }
    }

    void checkIntact() {
        String reason = this.failure;
        if (reason != null) {
            throw new IllegalStateException("nothing can be published or saved any more: " + reason);
        }
    }

    private static int slotOf(int publisher) {
        return (publisher + 1) * STRIDE;
    }

    /**
     * The saved kinds at the end of one generation. Sealing and finishing belong to the thread that saves; in between
     * any thread may read it that this one hands it to.
     */
    public final class Cut {
        private final long generation;
        private final long gameTime;
        private final Consumer<Cut> whenDrained;
        private final AtomicBoolean drained = new AtomicBoolean();

        /** Stays true, so that a finished cut can't be sealed again into the one after it. */
        private boolean sealed;

        /** Null until the cut is sealed and after it has finished. */
        private @Nullable Map<SlotKey<?>, Image<?>> changes;

        private Cut(long generation, long gameTime, Consumer<Cut> whenDrained) {
            this.generation = generation;
            this.gameTime = gameTime;
            this.whenDrained = whenDrained;
        }

        public long generation() {
            return this.generation;
        }

        public long gameTime() {
            return this.gameTime;
        }

        /** Whether nobody commits in this generation any more. */
        public boolean isDrained() {
            return this.drained.get();
        }

        private void checkDrained() {
            int count = SaveCuts.this.publishers.size();
            for (int i = 0; i < count; i++) {
                if (SaveCuts.this.announcements.get(slotOf(i)) == this.generation) {
                    return;
                }
            }
            if (!this.drained.compareAndSet(false, true)) {
                return;
            }

            SaveCuts.this.draining.compareAndSet(this, null);
            boolean handedOn = false;
            try {
                this.whenDrained.accept(this);
                handedOn = true;
            } finally {
                if (!handedOn) {
                    SaveCuts.this.fail("a save cut could not be handed on");
                }
            }
        }

        /** Gathers what the publishers committed. Once, before anything is read from the cut. */
        public void seal() {
            SaveCuts.this.checkIntact();
            if (!this.isDrained() || this.sealed) {
                throw new IllegalStateException("a save cut is sealed once, when it is drained");
            }
            this.sealed = true;

            Map<SlotKey<?>, Image<?>> changes = SaveCuts.this.unwritten;
            for (Publisher publisher : SaveCuts.this.publishers) {
                DirtyTable table = publisher.sealed(this.generation);
                if (table != null) {
                    table.forEach(image -> changes.merge(image.slot().key(), image,
                            (known, other) -> other.isNewerThan(known) ? other : known));
                    table.release();
                }
            }

            for (Image<?> image : changes.values()) {
                if (image.isPresent()) {
                    SaveCuts.this.world.put(image.slot().key(), image);
                } else {
                    SaveCuts.this.world.remove(image.slot().key());
                }
            }
            this.changes = changes;
        }

        /**
         * What the files don't have yet, each key with its latest image, which is absent where something was removed.
         * With what earlier cuts left unwritten.
         */
        public Collection<Image<?>> changes() {
            return Collections.unmodifiableCollection(this.sealedChanges().values());
        }

        /** Everything there was, whether or not it has changed. */
        public Collection<Image<?>> world() {
            this.sealedChanges();
            return Collections.unmodifiableCollection(SaveCuts.this.world.values());
        }

        /** What was at the key, or null for nothing. */
        @SuppressWarnings("unchecked")
        public <T> @Nullable Image<T> image(SlotKey<T> key) {
            this.sealedChanges();
            return (Image<T>) SaveCuts.this.world.get(key);
        }

        /**
         * Ends the cut, after which it can't be read and the next one can begin.
         *
         * @param failed keys of {@link #changes} that are not safely in the files. The next cut has them again.
         */
        public void finish(Set<SlotKey<?>> failed) {
            Map<SlotKey<?>, Image<?>> changes = this.sealedChanges();
            if (!changes.keySet().containsAll(failed)) {
                throw new IllegalArgumentException("only changes of the save cut can have failed");
            }

            changes.keySet().retainAll(failed);
            this.changes = null;
            SaveCuts.this.unwritten = changes;
            SaveCuts.this.cutting.set(false);
        }

        private Map<SlotKey<?>, Image<?>> sealedChanges() {
            if (this.changes == null) {
                throw new IllegalStateException("the save cut is not open for reading");
            }
            return this.changes;
        }
    }
}
