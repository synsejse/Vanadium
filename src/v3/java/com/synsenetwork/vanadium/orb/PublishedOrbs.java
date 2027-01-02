package com.synsenetwork.vanadium.orb;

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
 * The server thread's side of the published orbs of one level: it puts them there and takes them away. It never changes
 * what a turn has made of one. It never waits for a turn either: after a few attempts it gives up, and its caller tries
 * again in the next tick.
 */
final class PublishedOrbs {
    /** A turn publishes at most once per slot, so a second attempt rarely meets another. */
    private static final int ATTEMPTS = 4;

    private final Publications publications;
    private final Publisher publisher;
    private final int dimension;
    private final Plan plan;

    /** Orbs without turns whose state could not be taken away yet. */
    private final ArrayDeque<OrbTurn> unretired = new ArrayDeque<>();

    /**
     * @param publisher the server thread's
     * @param dimension the server's number for the level's dimension
     */
    PublishedOrbs(Publications publications, Publisher publisher, int dimension) {
        this.publications = publications;
        this.publisher = publisher;
        this.dimension = dimension;
        this.plan = publications.newPlan();
    }

    /**
     * Publishes an orb and makes its turns, which nobody has admitted to a pool yet. Null if that has to wait, because
     * an earlier life of the orb isn't taken away.
     */
    @Nullable OrbTurn create(OrbSimulation simulation, UUID orb, OrbState state, DropRange range) {
        Slot<OrbState> slot = this.publications.slots().slot(this.dimension, OrbState.KIND,
                orb.getMostSignificantBits(), orb.getLeastSignificantBits());
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<OrbState> image = this.plan.require(slot);
            if (image.isPresent()) {
                break;
            }
            this.plan.create(image, state);
            if (this.publish()) {
                return new OrbTurn(simulation, orb, slot, slot.observe().life(), range);
            }
        }
        this.plan.clear();
        this.publications.slots().forget(slot);
        return null;
    }

    /** Takes away an orb that has no other turn. Its last one can't be published after that. */
    void retire(OrbTurn orb) {
        if (!this.tryRetire(orb)) {
            this.unretired.add(orb);
        }
    }

    /** Takes away what could not be before. */
    void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            this.retire(this.unretired.remove());
        }
    }

    private boolean tryRetire(OrbTurn orb) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<OrbState> image = this.plan.require(orb.stateSlot());
            if (!image.isPresent() || image.life() != orb.life()) {
                this.plan.clear();
                return true;
            }
            this.plan.retire(image);
            if (this.publish()) {
                this.publications.slots().forget(orb.stateSlot());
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
