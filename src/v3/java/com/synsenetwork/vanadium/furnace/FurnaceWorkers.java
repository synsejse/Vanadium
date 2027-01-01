package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnClock;

import java.util.List;
import java.util.function.Predicate;

/** What the furnaces' turns of one level share. Any thread. */
final class FurnaceWorkers {
    final Publications publications;

    /** One for each worker, which no other thread uses. */
    final List<Plan> plans;
    final TurnClock clock;

    /** Makes a plan depend on the turns being let go, and returns whether they are. */
    final Predicate<Plan> running;

    /** Written by the server thread. */
    volatile FurnaceGate gate = FurnaceGate.OPEN;

    FurnaceWorkers(Publications publications, List<Plan> plans, TurnClock clock, Predicate<Plan> running) {
        this.publications = publications;
        this.plans = plans;
        this.clock = clock;
        this.running = running;
    }
}
