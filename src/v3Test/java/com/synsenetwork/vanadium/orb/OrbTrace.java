package com.synsenetwork.vanadium.orb;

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
 * Shows what the turns of a level's orbs have published, and holds one turn of one orb on its worker at a time. If the
 * orb gets other turns meanwhile, they pass. The gate runs on the workers. Everything else is the server thread's,
 * except {@link #release}.
 */
public final class OrbTrace implements OrbGate {
    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 90;

    private static final class Hold {
        private final UUID orb;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private Hold(UUID orb) {
            this.orb = orb;
        }
    }

    private final OrbTurns turns;

    /** The last one, or null before the first. Written by the server thread, read by workers. */
    private volatile @Nullable Hold hold;

    public OrbTrace(OrbTurns turns) {
        this.turns = turns;
    }

    @Override
    public void drafted(UUID orb, Vec3 published, Vec3 planned) {
        Hold current = this.hold;
        if (current == null || !orb.equals(current.orb)
                || !current.worker.compareAndSet(null, Thread.currentThread())) {
            return;
        }
        try {
            check(current.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held turn was interrupted", e);
        }
    }

    /** Holds the next turn of an orb once it has worked out its next tick. */
    public void hold(Entity orb) {
        Hold last = this.hold;
        check(last == null || last.released.getCount() == 0, "another turn is held");
        this.hold = new Hold(orb.getUUID());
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

    public boolean hasTurns(Entity orb) {
        return this.turns.adopted(orb) != null;
    }

    /** Where the orb is published, or null if it has no turns of its own. */
    public @Nullable Vec3 position(Entity orb) {
        OrbState state = this.state(orb);
        return state == null ? null : state.pose().position();
    }

    /** The published age in ticks, of an orb that has turns of its own. */
    public int age(Entity orb) {
        return Objects.requireNonNull(this.state(orb), "the orb has no turns").age();
    }

    private @Nullable OrbState state(Entity orb) {
        AdoptedOrb known = this.turns.adopted(orb);
        return known == null ? null : known.state();
    }
}
