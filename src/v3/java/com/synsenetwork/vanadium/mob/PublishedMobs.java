package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.UUID;

/**
 * The server thread's side of the published mobs of one level: it puts them there, moves them when something else has,
 * and takes them away, each time together with the cells that they are in. It never waits for a turn: after a few
 * attempts it returns false, and its caller tries again in the next tick.
 */
final class PublishedMobs {
    /**
     * A turn publishes at most once per slot, so a second attempt rarely meets another. Where many enter and leave the
     * same cell, each attempt can meet somebody else's.
     */
    private static final int ATTEMPTS = 4;

    private final Publications publications;
    private final Publisher publisher;
    private final int dimension;
    private final MobCells cells;
    private final Plan plan;

    /** Mobs without turns whose state could not be taken away yet. */
    private final ArrayDeque<MobTurn> unretired = new ArrayDeque<>();

    /**
     * @param publisher the server thread's
     * @param dimension the server's number for the level's dimension
     * @param cells     the level's, which its turns change, too
     */
    PublishedMobs(Publications publications, Publisher publisher, int dimension, MobCells cells) {
        this.publications = publications;
        this.publisher = publisher;
        this.dimension = dimension;
        this.cells = cells;
        this.plan = publications.newPlan();
    }

    /** Publishes a mob and makes its turns, which nobody has admitted to a pool yet. Null if that has to wait. */
    @Nullable MobTurn create(MobSimulation simulation, UUID mob, MobBody body, HostInput input,
                             EntityMotion motion, int entityId) {
        long high = mob.getMostSignificantBits();
        long low = mob.getLeastSignificantBits();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Slot<MobBody> bodySlot = this.publications.slots().slot(
                    new SlotKey<>(this.dimension, MobBody.KIND, high, low));
            Slot<HostInput> inputSlot = this.publications.slots().slot(
                    new SlotKey<>(this.dimension, HostInput.KIND, high, low));
            this.plan.clear();
            // In place of what an earlier life may have left: its last turn can't be published over this one.
            Image<MobBody> image = this.plan.require(bodySlot);
            this.plan.create(image, body);
            this.plan.create(this.plan.require(inputSlot), input);
            if (this.publishWithCells(image, body)) {
                return new MobTurn(simulation, mob, bodySlot, inputSlot, bodySlot.observe().life(),
                        motion.begin(entityId));
            }
            if (attempt + 1 == ATTEMPTS) {
                // A contested cell can keep a first adoption from publishing either slot.
                this.publications.slots().forget(bodySlot);
                this.publications.slots().forget(inputSlot);
            }
        }
        return null;
    }

    /** Puts the mob elsewhere, whatever its turns have made of it. A turn under way fails and begins from there. */
    boolean move(MobTurn mob, MobPose pose, Vec3 impulse) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<MobBody> image = this.plan.require(mob.bodySlot());
            MobBody body = image.value();
            if (body == null || image.life() != mob.life()) {
                return false;
            }
            MobBody moved = body.movedTo(pose, impulse);
            this.plan.update(image, moved);
            if (this.publishWithCells(image, moved)) {
                // Only the next turn begins from there.
                mob.motion().noteLivePose(moved.lastTurn() + 1);
                return true;
            }
        }
        return false;
    }

    /** Nobody else changes the input, so a turn neither prevents this nor has to begin again. */
    boolean tell(MobTurn mob, HostInput input) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<HostInput> image = this.plan.require(mob.inputSlot());
            if (!image.isPresent()) {
                return false;
            }
            this.plan.update(image, input);
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    /** Takes away a mob that has no other turn. Its last one can't be published after that. */
    void retire(MobTurn mob) {
        if (!this.tryRetire(mob)) {
            this.unretired.add(mob);
        }
    }

    /** Takes away what could not be before. */
    void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            this.retire(this.unretired.remove());
        }
    }

    private boolean tryRetire(MobTurn mob) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<MobBody> body = this.plan.require(mob.bodySlot());
            if (!body.isPresent() || body.life() != mob.life()) {
                // Somebody of a later life is there.
                this.plan.clear();
                return true;
            }
            this.plan.retire(body);
            this.plan.retire(this.plan.require(mob.inputSlot()));
            if (this.publishWithCells(body, null)) {
                this.publications.slots().forget(mob.bodySlot());
                this.publications.slots().forget(mob.inputSlot());
                return true;
            }
        }
        return false;
    }

    /**
     * Publishes the plan, which changes this body, with the cells that the body enters and leaves.
     *
     * @param after what the plan puts there, or null if it takes the body away
     */
    private boolean publishWithCells(Image<MobBody> before, @Nullable MobBody after) {
        try {
            this.cells.stage(this.plan, before, after);
            return this.publish();
        } finally {
            this.cells.forgetEmpty(before, after);
        }
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        this.plan.clear();
        return applied;
    }
}
