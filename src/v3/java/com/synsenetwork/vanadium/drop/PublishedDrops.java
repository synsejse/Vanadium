package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.UUID;

/**
 * The server thread's side of the published items of one level: it puts them there, says how far they may go, and takes
 * them away. It never changes what a turn has made of one. It never waits for a turn either: after a few attempts it
 * gives up, and its caller tries again in the next tick.
 */
final class PublishedDrops {
    /** A turn publishes at most once per slot, so a second attempt rarely meets another. */
    private static final int ATTEMPTS = 4;

    private final Publications publications;
    private final Publisher publisher;
    private final int dimension;
    private final Plan plan;

    /** Items without turns whose state could not be taken away yet. */
    private final ArrayDeque<DropTurn> unretired = new ArrayDeque<>();

    /**
     * @param publisher the server thread's
     * @param dimension the server's number for the level's dimension
     */
    PublishedDrops(Publications publications, Publisher publisher, int dimension) {
        this.publications = publications;
        this.publisher = publisher;
        this.dimension = dimension;
        this.plan = publications.newPlan();
    }

    /**
     * Publishes an item and makes its turns, which nobody has admitted to a pool yet. Null if that has to wait, because
     * an earlier life of the item isn't taken away.
     */
    @Nullable DropTurn create(DropSimulation simulation, UUID drop, DropState state, DropRange range) {
        Slot<DropState> stateSlot = this.slot(DropState.KIND, drop);
        Slot<DropRange> rangeSlot = this.slot(DropRange.KIND, drop);
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<DropState> image = this.plan.require(stateSlot);
            if (image.isPresent()) {
                break;
            }
            this.plan.create(image, state);
            this.plan.create(this.plan.require(rangeSlot), range);
            if (this.publish()) {
                return new DropTurn(simulation, drop, stateSlot, rangeSlot, stateSlot.observe().life());
            }
        }
        this.plan.clear();
        this.forgetEmpty(drop);
        return null;
    }

    /** Nobody else changes the range, so a turn neither prevents this nor has to begin again. */
    boolean tell(DropTurn drop, DropRange range) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<DropRange> image = this.plan.require(drop.rangeSlot());
            if (!image.isPresent()) {
                this.plan.clear();
                return false;
            }
            this.plan.update(image, range);
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    /** Takes away an item that has no other turn. Its last one can't be published after that. */
    void retire(DropTurn drop) {
        if (!this.tryRetire(drop)) {
            this.unretired.add(drop);
        }
    }

    /** Takes away what could not be before. */
    void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            this.retire(this.unretired.remove());
        }
    }

    private boolean tryRetire(DropTurn drop) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<DropState> state = this.plan.require(drop.stateSlot());
            if (!state.isPresent() || state.life() != drop.life()) {
                this.plan.clear();
                return true;
            }
            this.plan.retire(state);
            this.plan.retire(this.plan.require(drop.rangeSlot()));
            if (this.publish()) {
                this.forgetEmpty(drop.uuid());
                return true;
            }
        }
        return false;
    }

    /** Drops the slots of an item in which there is nothing. */
    private void forgetEmpty(UUID drop) {
        this.publications.slots().forget(this.slot(DropState.KIND, drop));
        this.publications.slots().forget(this.slot(DropRange.KIND, drop));
    }

    private <T> Slot<T> slot(Kind<T> kind, UUID drop) {
        return this.publications.slots().slot(new SlotKey<>(this.dimension, kind, drop.getMostSignificantBits(),
                drop.getLeastSignificantBits()));
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        this.plan.clear();
        return applied;
    }
}
