package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * Finds out on the workers whether one villager gets to one of some places: an owner of its own, with a slice of its
 * search in each turn. It changes nothing and reserves nothing. Its answer goes into a queue, and the host decides.
 */
final class PoiProbe implements Turn {
    private final UUID villager;
    private final WalkSearch search;
    private final Predicate<Plan> running;
    private final BiFunction<Plan, TurnHandle, TerrainView> terrain;
    private final Queue<PoiProbe> answered;
    private final ProbeGate gate;

    /** Only to read with. Nothing is published, because the host checks a way as a whole. */
    private final Plan plan;

    /** The turn's. */
    private boolean done;

    /**
     * @param running  makes a plan depend on the turns being let go, and returns whether they are
     * @param terrain  what a plan may read, and whom to signal once something that it missed is there
     * @param plan     its own
     * @param answered gets this once the search is over; safe for any thread, without a limit
     */
    PoiProbe(UUID villager, WalkSearch search, Predicate<Plan> running,
             BiFunction<Plan, TurnHandle, TerrainView> terrain, Plan plan, Queue<PoiProbe> answered, ProbeGate gate) {
        this.villager = villager;
        this.search = search;
        this.running = running;
        this.terrain = terrain;
        this.plan = plan;
        this.answered = answered;
        this.gate = gate;
    }

    /** For whoever took this from the queue of answers. Null if no place can be reached. */
    @Nullable FoundWay way() {
        return this.search.way();
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        // While frozen it asks for no other turn: everyone gets one when the turns go on.
        if (!this.done && this.running.test(this.plan)) {
            this.done = this.search.advance(this.terrain.apply(this.plan, handle));
            if (this.done) {
                if (this.search.way() != null) {
                    this.gate.found(this.villager);
                }
                this.answered.add(this);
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
        return "the way of villager " + this.villager + " to a bed, job site or bell";
    }
}
