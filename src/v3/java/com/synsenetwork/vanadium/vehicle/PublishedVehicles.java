package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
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
import java.util.List;
import java.util.UUID;

/**
 * The server thread's side of the published boats of one level: it puts them there with the claims on their riders,
 * moves them when something else has, and takes them away. It never waits for a turn: after a few attempts it returns
 * false, and its caller tries again in the next tick.
 */
final class PublishedVehicles {
    /** A turn publishes at most once per slot, so a second attempt rarely meets another. */
    private static final int ATTEMPTS = 4;

    /** @param riders whose claims go with the boat */
    private record Retiring(VehicleTurn boat, List<Rider> riders) {
    }

    private final Publications publications;
    private final Publisher publisher;
    private final int dimension;
    private final Plan plan;

    /** Boats without turns whose state could not be taken away yet. */
    private final ArrayDeque<Retiring> unretired = new ArrayDeque<>();

    /**
     * @param publisher the server thread's
     * @param dimension the server's number for the level's dimension
     */
    PublishedVehicles(Publications publications, Publisher publisher, int dimension) {
        this.publications = publications;
        this.publisher = publisher;
        this.dimension = dimension;
        this.plan = publications.newPlan();
    }

    /**
     * Publishes a boat and makes its turns, which nobody has admitted to a pool yet. Null if that has to wait: an
     * earlier life of the boat isn't taken away, or another boat still has a claim on one of the riders.
     */
    @Nullable VehicleTurn create(VehicleSimulation simulation, UUID boat, VehicleTree tree, VehicleInput input,
                                 EntityMotion motion, int entityId) {
        Slot<VehicleTree> treeSlot = this.slot(VehicleTree.KIND, boat);
        Slot<VehicleInput> inputSlot = this.slot(VehicleInput.KIND, boat);
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<VehicleTree> image = this.plan.require(treeSlot);
            if (image.isPresent() || !this.claim(boat, tree.riders())) {
                break;
            }
            this.plan.create(image, tree);
            this.plan.create(this.plan.require(inputSlot), input);
            if (this.publish()) {
                return new VehicleTurn(simulation, boat, treeSlot, inputSlot, treeSlot.observe().life(),
                        motion.begin(entityId));
            }
        }
        this.plan.clear();
        this.forgetEmpty(boat, tree.riders());
        return null;
    }

    /** Adds the claims to the plan. False if one of the riders has one. */
    private boolean claim(UUID boat, List<Rider> riders) {
        for (Rider rider : riders) {
            Image<RiderClaim> claim = this.plan.require(this.slot(RiderClaim.KIND, rider.uuid()));
            if (claim.isPresent()) {
                return false;
            }
            this.plan.create(claim, new RiderClaim(boat));
        }
        return true;
    }

    /** Puts the boat elsewhere, whatever its turns have made of it. A turn under way fails and begins from there. */
    boolean move(VehicleTurn boat, BoatPose pose, Vec3 impulse) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<VehicleTree> image = this.plan.require(boat.treeSlot());
            VehicleTree tree = image.value();
            if (tree == null || image.life() != boat.life()) {
                this.plan.clear();
                return false;
            }
            this.plan.update(image, tree.movedTo(pose, impulse));
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    /** Nobody else changes the input, so a turn neither prevents this nor has to begin again. */
    boolean tell(VehicleTurn boat, VehicleInput input) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<VehicleInput> image = this.plan.require(boat.inputSlot());
            if (!image.isPresent()) {
                this.plan.clear();
                return false;
            }
            this.plan.update(image, input);
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    /** Takes away a boat that has no other turn. Its last one can't be published after that. */
    void retire(VehicleTurn boat) {
        VehicleTree tree = boat.tree();
        if (tree != null) {
            this.retire(new Retiring(boat, tree.riders()));
        }
    }

    /** Takes away what could not be before. */
    void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            this.retire(this.unretired.remove());
        }
    }

    private void retire(Retiring retiring) {
        if (!this.tryRetire(retiring)) {
            this.unretired.add(retiring);
        }
    }

    private boolean tryRetire(Retiring retiring) {
        VehicleTurn boat = retiring.boat();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<VehicleTree> tree = this.plan.require(boat.treeSlot());
            if (!tree.isPresent() || tree.life() != boat.life()) {
                this.plan.clear();
                return true;
            }
            this.plan.retire(tree);
            this.plan.retire(this.plan.require(boat.inputSlot()));
            for (Rider rider : retiring.riders()) {
                this.plan.retire(this.plan.require(this.slot(RiderClaim.KIND, rider.uuid())));
            }
            if (this.publish()) {
                this.forgetEmpty(boat.uuid(), retiring.riders());
                return true;
            }
        }
        return false;
    }

    /** Drops the slots of a boat and its riders in which there is nothing. */
    private void forgetEmpty(UUID boat, List<Rider> riders) {
        this.publications.slots().forget(this.slot(VehicleTree.KIND, boat));
        this.publications.slots().forget(this.slot(VehicleInput.KIND, boat));
        for (Rider rider : riders) {
            this.publications.slots().forget(this.slot(RiderClaim.KIND, rider.uuid()));
        }
    }

    private <T> Slot<T> slot(Kind<T> kind, UUID entity) {
        return this.publications.slots().slot(new SlotKey<>(this.dimension, kind, entity.getMostSignificantBits(),
                entity.getLeastSignificantBits()));
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        this.plan.clear();
        return applied;
    }
}
