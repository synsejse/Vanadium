package com.synsenetwork.vanadium.publication;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The published state of one server: its {@link Slots}, a {@link Publisher} per worker, and its {@link SaveCuts}.
 *
 * <p>A worker reads what it needs through a {@link Plan}, works out the new values in private and publishes them
 * together:
 *
 * <pre>{@code
 * plan.clear();
 * Image<Hopper> hopper = plan.require(slots.slot(hopperKey));
 * Image<Chest> chest = plan.require(slots.slot(chestKey));
 * plan.update(hopper, hopper.value().withoutOne());
 * plan.update(chest, chest.value().withOneMore());
 * return publisher.publish(plan);
 * }</pre>
 *
 * <p>After {@link PublishResult#RETRY} nothing has happened, and the turn is planned again, later if its slot is
 * contested. There is no queue for that here: whoever schedules the turns decides who is next.
 */
public final class Publications {
    private final int maxChanges;
    private final int maxKeys;
    private final Slots slots = new Slots();
    private final List<Publisher> publishers = new ArrayList<>();
    private final SaveCuts saves;

    /** Numbers the lives of everything there is. Shared, but only what comes into being takes one. */
    private final AtomicLong lives = new AtomicLong();

    /**
     * @param publishers how many threads publish
     * @param maxChanges slots that one plan can change
     * @param maxKeys    slots that one plan can depend on, including those it changes
     */
    public Publications(int publishers, int maxChanges, int maxKeys) {
        this(publishers, maxChanges, maxKeys, StepGate.OPEN);
    }

    /** For tests, which hold publishers at a step. */
    Publications(int publishers, int maxChanges, int maxKeys, StepGate gate) {
        if (publishers < 1 || maxChanges < 1 || maxKeys < maxChanges) {
            throw new IllegalArgumentException("needs a publisher, a change per plan and as many keys as changes");
        }

        this.maxChanges = maxChanges;
        this.maxKeys = maxKeys;
        this.saves = new SaveCuts(this.publishers, publishers, gate);
        for (int i = 0; i < publishers; i++) {
            this.publishers.add(new Publisher(i, this.slots, this.saves, gate));
        }
    }

    public Slots slots() {
        return this.slots;
    }

    public SaveCuts saves() {
        return this.saves;
    }

    /** The publisher of a worker, which no other thread uses. */
    public Publisher publisher(int worker) {
        return this.publishers.get(worker);
    }

    /** An empty plan, to be kept and reused. Any publisher of this server can publish it, and no other. */
    public Plan newPlan() {
        return new Plan(this.slots, this.maxChanges, this.maxKeys, this.lives);
    }
}
