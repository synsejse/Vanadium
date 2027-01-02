package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.UUID;

/**
 * The server thread's side of the published falling blocks of one level: it puts them there and takes them
 * away. It never changes what a turn has made of one. It never waits for a turn either: after a few attempts it gives
 * up, and its caller tries again in the next tick.
 */
final class PublishedFalls {
    /** A turn publishes at most once per slot, so a second attempt rarely meets another. */
    private static final int ATTEMPTS = 4;

    private final Publications publications;
    private final Publisher publisher;
    private final int dimension;
    private final Plan plan;

    /** Blocks without turns whose state could not be taken away yet. */
    private final ArrayDeque<FallTurn> unretired = new ArrayDeque<>();

    /**
     * @param publisher the server thread's
     * @param dimension the server's number for the level's dimension
     */
    PublishedFalls(Publications publications, Publisher publisher, int dimension) {
        this.publications = publications;
        this.publisher = publisher;
        this.dimension = dimension;
        this.plan = publications.newPlan();
    }

    /**
     * Publishes a falling block and makes its turns, which nobody has admitted to a pool yet. Null if that has to
     * wait, because an earlier life of the block isn't taken away.
     */
    @Nullable FallTurn create(FallSimulation simulation, UUID block, FallState state, DropRange range) {
        Slot<FallState> slot = this.publications.slots().slot(this.dimension, FallState.KIND,
                block.getMostSignificantBits(), block.getLeastSignificantBits());
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<FallState> image = this.plan.require(slot);
            if (image.isPresent()) {
                break;
            }
            this.plan.create(image, state);
            if (this.publish()) {
                return new FallTurn(simulation, block, slot, slot.observe().life(), range);
            }
        }
        this.plan.clear();
        this.publications.slots().forget(slot);
        return null;
    }

    /** Takes away a block that has no other turn. Its last one can't be published after that. */
    void retire(FallTurn fall) {
        if (!this.tryRetire(fall)) {
            this.unretired.add(fall);
        }
    }

    /** Takes away what could not be before. */
    void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            this.retire(this.unretired.remove());
        }
    }

    private boolean tryRetire(FallTurn fall) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<FallState> image = this.plan.require(fall.stateSlot());
            if (!image.isPresent() || image.life() != fall.life()) {
                this.plan.clear();
                return true;
            }
            this.plan.retire(image);
            if (this.publish()) {
                this.publications.slots().forget(fall.stateSlot());
                return true;
            }
        }
        return false;
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        this.plan.clear();
        return applied;
    }
}
