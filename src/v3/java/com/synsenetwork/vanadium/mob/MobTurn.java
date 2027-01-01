package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.tracking.MotionPublisher;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * The turns of one mob: one per slot, and only the newest if it missed some. Each works out the next {@link MobBody} in
 * private, with the {@link ProjectionEvidence} for the server thread, and publishes it if the body, the terrain and the
 * clock's policy are still what it began with. What the bodies around it do meanwhile makes it begin again only where
 * both enter or leave the same cell ({@link MobCells}). It asks for its next turn itself and never for the server
 * thread.
 */
final class MobTurn implements Turn {
    /** Before it tries again after somebody else's change. */
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final MobSimulation simulation;
    private final UUID mob;
    private final Slot<MobBody> body;
    private final Slot<HostInput> input;
    private final MotionPublisher motion;

    /** The body's. A later one at the same key belongs to another turn. */
    private final long life;

    MobTurn(MobSimulation simulation, UUID mob, Slot<MobBody> body, Slot<HostInput> input, long life,
            MotionPublisher motion) {
        this.simulation = simulation;
        this.mob = mob;
        this.body = body;
        this.input = input;
        this.motion = motion;
        this.life = life;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        MobSimulation.Worker own = this.simulation.worker(worker);
        Plan plan = own.plan();
        plan.clear();
        try {
            this.advance(handle, own, plan);
        } finally {
            // Otherwise it keeps the terrain alive that it read.
            plan.clear();
        }
    }

    private void advance(TurnHandle handle, MobSimulation.Worker worker, Plan plan) {
        Image<MobBody> image = plan.require(this.body);
        MobBody current = image.value();
        HostInput input = this.input.observe().value();
        if (current == null || input == null || image.life() != this.life || current.handedBack()) {
            return;
        }
        if (!this.simulation.requireRunning(plan)) {
            this.motion.flush();
            return;
        }

        long slot = this.simulation.clock().slot();
        if (slot <= current.lastTurn()) {
            handle.scheduleSlot(this.simulation.clock(), current.lastTurn() + 1);
            return;
        }

        Vec3 push = worker.contacts().pull(this.body, current, slot);
        TerrainView terrain = this.simulation.terrain(plan, handle);
        MobBody next = worker.motion().advance(current, input, terrain, slot, push);
        if (next == null) {
            // It stands still until the terrain is there, and its viewers should see it where it does.
            this.motion.flush();
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
            return;
        }
        ProjectionEvidence evidence = worker.survey().survey(current, next, terrain);
        if (evidence != null) {
            next = next.withEvidence(evidence);
        }
        plan.update(image, next);
        TurnGate gate = this.simulation.gate();

        PublishResult result;
        try {
            this.simulation.cells().stage(plan, image, next);
            if (gate != TurnGate.OPEN) {
                gate.drafted(this.mob, current.pose().position(), next.pose().position());
                if (next.intent().chores().bites() != current.intent().chores().bites()) {
                    gate.bite(this.mob);
                }
            }
            result = worker.publisher().publish(plan);
        } finally {
            this.simulation.cells().forgetEmpty(image, next);
        }

        if (result == PublishResult.RETRY) {
            handle.schedule(System.nanoTime() + RETRY_NANOS);
        } else if (next.handedBack()) {
            // This was the last turn, and the server thread may be a while.
            this.motion.flush();
        } else {
            gate.published(this.mob);
            if (!next.impulse().equals(current.impulse())) {
                // Vanilla doesn't wait for the interval either after a push.
                this.motion.expedite();
            }
            MobPose pose = next.pose();
            this.motion.publish(slot, pose.position(), pose.yRot(), pose.xRot(), pose.onGround());
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
            if (this.simulation.clock().isFrozen()) {
                // If the clock stopped before that, no turn comes until it goes on.
                this.motion.flush();
            }
        }
    }

    /** The published state, or null if this mob has no turns of its own any more. Any thread. */
    @Nullable MobBody body() {
        Image<MobBody> image = this.body.observe();
        return image.life() == this.life ? image.value() : null;
    }

    MotionPublisher motion() {
        return this.motion;
    }

    Slot<MobBody> bodySlot() {
        return this.body;
    }

    Slot<HostInput> inputSlot() {
        return this.input;
    }

    long life() {
        return this.life;
    }

    @Override
    public String toString() {
        return "mob " + this.mob;
    }
}
