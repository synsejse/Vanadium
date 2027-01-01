package com.synsenetwork.vanadium.runtime;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnPool;

/**
 * Whether turns may run, as a published state that plans depend on, and the {@link TurnClock} that goes with it. Each
 * change of the rate or the freeze replaces the image, so that no plan made before it can be published after it.
 *
 * <p>Held until the first {@link #sync}. The server thread changes it; any thread asks.
 */
public final class RunPolicy {
    private enum State {
        RUNNING,
        /** Before the start, while frozen and while the clock changes. */
        HELD,
        STOPPED
    }

    private static final Kind<State> KIND = Kind.inMemory(1, "run policy");
    /** Belongs to no dimension. */
    private static final SlotKey<State> KEY = new SlotKey<>(-1, KIND, 0);

    private final Publisher publisher;
    private final TurnClock clock;
    private final Slot<State> slot;
    private final Plan plan;

    /** What is published, and the clock's rate. The server thread's. */
    private State state = State.HELD;
    /** 0 before the first {@link #sync}. */
    private long nanosPerSlot;

    /** @param publisher the server thread's */
    public RunPolicy(Publications publications, Publisher publisher, TurnClock clock) {
        this.publisher = publisher;
        this.clock = clock;
        this.slot = publications.slots().slot(KEY);
        this.plan = publications.newPlan();
        clock.freeze();
        this.publish(State.HELD);
    }

    /** Makes the plan depend on the policy, and returns whether turns run under it. Any thread. */
    public boolean require(Plan plan) {
        return plan.require(this.slot).value() == State.RUNNING;
    }

    /**
     * Takes over what {@code /tick} says, and gives every owner a signal if turns go on. Does nothing if that has not
     * changed, or after {@link #stop}.
     */
    public void sync(TurnPool turns, boolean frozen, long nanosPerSlot) {
        State wanted = frozen ? State.HELD : State.RUNNING;
        if (this.state == State.STOPPED || this.state == wanted && this.nanosPerSlot == nanosPerSlot) {
            return;
        }

        // Held while the clock changes: who is told to run and then asks for the slot never gets the old clock's.
        if (this.state == State.RUNNING) {
            this.publish(State.HELD);
        }
        this.clock.setNanosPerSlot(nanosPerSlot);
        this.nanosPerSlot = nanosPerSlot;
        if (frozen) {
            this.clock.freeze();
            return;
        }

        this.clock.resume();
        this.publish(State.RUNNING);
        turns.signalAll();
    }

    /** Lets no plan that depends on the policy be published any more. For good. */
    public void stop() {
        this.publish(State.STOPPED);
        this.clock.freeze();
    }

    /** Nobody else changes the slot, so it only tries again when a save cut began meanwhile. */
    private void publish(State next) {
        PublishResult result;
        do {
            this.plan.clear();
            Image<State> image = this.plan.require(this.slot);
            if (image.isPresent()) {
                this.plan.update(image, next);
            } else {
                this.plan.create(image, next);
            }
            result = this.publisher.publish(this.plan);
        } while (result == PublishResult.RETRY);
        this.state = next;
    }
}
