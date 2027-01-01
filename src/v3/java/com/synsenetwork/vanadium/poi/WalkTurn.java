package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;

import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * Searches on the workers for one villager's way to where it wants to go: an owner of its own, with a slice of the
 * search in each turn. It changes nothing. The villager asks for the answer in its own ticks and checks it again.
 */
final class WalkTurn implements Turn {
    private final UUID villager;
    private final WalkSearch search;
    private final Predicate<Plan> running;
    private final BiFunction<Plan, TurnHandle, TerrainView> terrain;
    private final ProbeGate gate;

    /** Only to read with. Nothing is published, because the host checks a way as a whole. */
    private final Plan plan;

    /** Written by the last turn that searches, after everything else. From then on the search is the host's. */
    private volatile boolean answered;

    /**
     * @param running makes a plan depend on the turns being let go, and returns whether they are
     * @param terrain what a plan may read, and whom to signal once something that it missed is there
     * @param plan    its own
     */
    WalkTurn(UUID villager, WalkSearch search, Predicate<Plan> running,
             BiFunction<Plan, TurnHandle, TerrainView> terrain, Plan plan, ProbeGate gate) {
        this.villager = villager;
        this.search = search;
        this.running = running;
        this.terrain = terrain;
        this.plan = plan;
        this.gate = gate;
    }

    /** Any thread. */
    boolean isAnswered() {
        return this.answered;
    }

    /** Once it {@linkplain #isAnswered has answered}. Whether {@link #way} leads all the way. */
    boolean reachesGoal() {
        return this.search.way() != null;
    }

    /** Once it {@linkplain #isAnswered has answered}. To the goal, or as near as the villager gets. */
    FoundWay way() {
        return this.search.nearestWay();
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        // While frozen it asks for no other turn: everyone gets one when the turns go on.
        if (!this.answered && this.running.test(this.plan)) {
            if (this.search.advance(this.terrain.apply(this.plan, handle))) {
                if (this.search.way() != null) {
                    this.gate.found(this.villager);
                }
                this.answered = true;
            } else if (!this.search.isWaiting()) {
                handle.signal();
            }
        }
        // Lets go of the images.
        this.plan.clear();
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the walk of villager " + this.villager;
    }
}
