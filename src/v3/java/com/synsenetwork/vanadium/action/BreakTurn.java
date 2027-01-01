package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.action.BreakRequest.Verdict;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks the blocks that one connection's player breaks, in the order of the inputs, against captured terrain alone.
 * It changes nothing: a verdict only tells {@link PredictedActions} what to do, and nobody waits for it. Like all
 * players' turns, it also runs during {@code /tick freeze}.
 */
final class BreakTurn implements Turn {
    /** Requests that no turn has looked at yet, settled ones included, so that a slow worker holds only so many. */
    static final int MAX_QUEUED = 16;

    private final Publications publications;
    private final TurnPool turns;
    private final int home;

    /** The turn's. */
    private final Plan plan;

    private final Queue<BreakRequest> inbox = new ConcurrentLinkedQueue<>();

    /** At least as many as are in {@link #inbox}. Only the host adds to it. */
    private final AtomicInteger queued = new AtomicInteger();

    /** The host's. Null until the first request: most of the time a player breaks nothing of this kind. */
    private @Nullable TurnHandle handle;
    private boolean retired;

    /** @param home the worker that runs it if that one has time */
    BreakTurn(Publications publications, TurnPool turns, int home) {
        this.publications = publications;
        this.turns = turns;
        this.home = home;
        this.plan = publications.newPlan();
    }

    /** Host. False if no turn will answer: the pool or the queue is full, or the server or the session ends. */
    boolean submit(BreakRequest request) {
        if (this.retired) {
            return false;
        }
        if (this.queued.get() >= MAX_QUEUED) {
            // The turn may wait for terrain that never comes, and has to hear that the host settled those requests.
            if (this.handle != null) {
                this.handle.signal();
            }
            return false;
        }
        if (this.handle == null) {
            this.handle = this.turns.admit(TurnPriority.PLAYER, this.home, this);
            if (this.handle == null) {
                return false;
            }
        }

        this.queued.incrementAndGet();
        this.inbox.add(request);
        return this.handle.signal();
    }

    /** Host. No turn begins after this. Calling it again does nothing. */
    void retire() {
        this.retired = true;
        if (this.handle != null) {
            this.handle.retire();
        }
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        BreakRequest request = this.inbox.peek();
        while (request != null) {
            if (!request.isSettled()) {
                boolean answered = this.answer(request, handle, worker);
                // Lets go of the images.
                this.plan.clear();
                if (!answered) {
                    return;
                }
            }

            this.inbox.remove();
            this.queued.decrementAndGet();
            request = this.inbox.peek();
        }
    }

    /** One attempt. False if another turn has to follow, which has been asked for. */
    private boolean answer(BreakRequest request, TurnHandle handle, int worker) {
        BreakInput input = request.input;
        BlockPos pos = input.pos();
        this.plan.clear();
        TerrainSection section = input.terrain().view(this.plan, handle).section(
                SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getY()),
                SectionPos.blockToSectionCoord(pos.getZ()));
        if (section == null) {
            return false;
        }

        boolean possible = section.stateId(pos.getX(), pos.getY(), pos.getZ()) == input.stateId()
                && new AABB(pos).distanceToSqr(input.eye()) < input.range() * input.range();
        // Changes nothing, and so only checks that the column and the section are still these.
        if (this.publications.publisher(worker).publish(this.plan) == PublishResult.RETRY) {
            handle.signal();
            return false;
        }
        request.answer(possible ? Verdict.POSSIBLE : Verdict.REFUSED);
        return true;
    }

    @Override
    public String toString() {
        return "block breaks of a player";
    }
}
