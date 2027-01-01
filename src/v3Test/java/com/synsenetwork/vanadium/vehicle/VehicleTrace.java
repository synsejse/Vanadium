package com.synsenetwork.vanadium.vehicle;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Shows what the turns of a level's boats have published, and holds one turn of one boat on its worker at a time. The
 * gate runs on the workers. Everything else is the server thread's, except {@link #release}.
 */
public final class VehicleTrace implements VehicleGate {
    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 90;

    private static final class Hold {
        private final UUID boat;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private Hold(UUID boat) {
            this.boat = boat;
        }
    }

    private final VehicleTurns turns;

    /** The last one, or null before the first. Written by the server thread, read by workers. */
    private volatile @Nullable Hold hold;

    public VehicleTrace(VehicleTurns turns) {
        this.turns = turns;
    }

    @Override
    public void drafted(UUID boat, Vec3 published, Vec3 planned) {
        Hold current = this.hold;
        if (current == null || !boat.equals(current.boat) || current.released.getCount() == 0) {
            return;
        }
        check(current.worker.compareAndSet(null, Thread.currentThread()),
                "a boat has a second turn while one is held");
        try {
            check(current.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held turn was interrupted", e);
        }
    }

    /** Holds the next turn of a boat once it has worked out a pose. */
    public void hold(Entity boat) {
        Hold last = this.hold;
        check(last == null || last.released.getCount() == 0, "another turn is held");
        this.hold = new Hold(boat.getUUID());
        this.turns.setGate(this);
    }

    /** The worker that is held, or null if the turn hasn't come yet. */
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

    /** Where the boat is published, or null if it has no turns of its own. */
    public @Nullable Vec3 position(Entity boat) {
        VehicleTree tree = this.tree(boat);
        return tree == null ? null : tree.pose().position();
    }

    /** Who is published in the boat, in the order of the seats. Nobody if it has no turns of its own. */
    public List<UUID> riders(Entity boat) {
        VehicleTree tree = this.tree(boat);
        return tree == null ? List.of() : tree.riders().stream().map(Rider::uuid).toList();
    }

    private @Nullable VehicleTree tree(Entity boat) {
        AdoptedBoat known = this.turns.adopted(boat);
        return known == null ? null : known.tree();
    }
}
