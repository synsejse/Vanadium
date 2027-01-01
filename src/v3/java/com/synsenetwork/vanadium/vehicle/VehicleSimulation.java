package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;

import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * What the turns of one level's boats share. It knows neither the server nor the level, so that turns can be tested
 * without a server.
 */
final class VehicleSimulation {
    /** What belongs to one worker: no two turns use it at the same time. */
    record Worker(Publisher publisher, Plan plan, BoatMotion motion) {
    }

    private final Worker[] workers;
    private final TurnClock clock;
    private final Predicate<Plan> running;
    private final BiFunction<Plan, TurnHandle, TerrainView> terrain;
    private volatile VehicleGate gate = VehicleGate.OPEN;

    /**
     * @param workers how many threads run turns; their publishers are the first ones
     * @param running makes a plan depend on the turns being let go, and says whether they are
     * @param terrain what a plan reads, for an owner that gets a signal once something missing is there
     */
    VehicleSimulation(Publications publications, int workers, TurnClock clock, Predicate<Plan> running,
                      BiFunction<Plan, TurnHandle, TerrainView> terrain, BoatBlocks blocks) {
        this.workers = new Worker[workers];
        for (int i = 0; i < workers; i++) {
            this.workers[i] = new Worker(publications.publisher(i), publications.newPlan(), new BoatMotion(blocks));
        }
        this.clock = clock;
        this.running = running;
        this.terrain = terrain;
    }

    Worker worker(int index) {
        return this.workers[index];
    }

    TurnClock clock() {
        return this.clock;
    }

    boolean requireRunning(Plan plan) {
        return this.running.test(plan);
    }

    TerrainView terrain(Plan plan, TurnHandle owner) {
        return this.terrain.apply(plan, owner);
    }

    VehicleGate gate() {
        return this.gate;
    }

    /** For tests, from any thread. Turns that are under way may still pass the old one. */
    void setGate(VehicleGate gate) {
        this.gate = gate;
    }
}
