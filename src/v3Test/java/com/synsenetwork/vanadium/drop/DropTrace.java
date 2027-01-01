package com.synsenetwork.vanadium.drop;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Shows what the turns of a level's items have published, and holds one turn of one item on its worker at a time. If
 * the item gets other turns meanwhile, they pass. The gate runs on the workers. Everything else is the server thread's,
 * except {@link #release}.
 */
public final class DropTrace implements DropGate {
    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 90;

    private static final class Hold {
        private final UUID drop;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private Hold(UUID drop) {
            this.drop = drop;
        }
    }

    private final DropTurns turns;

    /** The last one, or null before the first. Written by the server thread, read by workers. */
    private volatile @Nullable Hold hold;

    public DropTrace(DropTurns turns) {
        this.turns = turns;
    }

    @Override
    public void drafted(UUID drop, Vec3 published, Vec3 planned) {
        Hold current = this.hold;
        if (current == null || !drop.equals(current.drop)
                || !current.worker.compareAndSet(null, Thread.currentThread())) {
            return;
        }
        try {
            check(current.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held turn was interrupted", e);
        }
    }

    /** Holds the next turn of an item once it has worked out its next tick. */
    public void hold(Entity item) {
        Hold last = this.hold;
        check(last == null || last.released.getCount() == 0, "another turn is held");
        this.hold = new Hold(item.getUUID());
        this.turns.setGate(this);
    }

    /** The worker that is held, or null if the turn hasn't come yet. Stays after the release. */
    public @Nullable Thread heldWorker() {
        return Objects.requireNonNull(this.hold, "nothing is held").worker.get();
    }

    /** Lets the turn go on. Without one, or a second time, it does nothing. Any thread. */
    public void release() {
        Hold current = this.hold;
        if (current != null) {
            current.released.countDown();
        }
    }

    public boolean hasTurns(Entity item) {
        return this.turns.adopted(item) != null;
    }

    /** Where the item is published, or null if it has no turns of its own. */
    public @Nullable Vec3 position(Entity item) {
        DropState state = this.state(item);
        return state == null ? null : state.pose().position();
    }

    /** The published age in ticks, of an item that has turns of its own. */
    public int age(Entity item) {
        return Objects.requireNonNull(this.state(item), "the item has no turns").timers().age();
    }

    /** Whether a turn has found nothing around the item that vanilla has to look at. */
    public boolean hasEvidence(Entity item) {
        DropState state = this.state(item);
        return state != null && state.evidence() != null;
    }

    private @Nullable DropState state(Entity item) {
        AdoptedDrop known = this.turns.adopted(item);
        return known == null ? null : known.state();
    }
}
