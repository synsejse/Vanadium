package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;

import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * What the turns of one level's falling blocks share. It knows neither the server nor the level, so that turns can be
 * tested without a server.
 */
final class FallSimulation {
    /** What belongs to one worker: no two turns use it at the same time. */
    record Worker(Publisher publisher, Plan plan, FallMotion motion) {
    }

    private final Worker[] workers;
    private final TurnClock clock;
    private final Predicate<Plan> running;
    private final BiFunction<Plan, TurnHandle, TerrainView> terrain;

    /** Replaced by the server thread when the tags are reloaded. */
    private volatile FallBlocks blocks;
    private volatile FallGate gate = FallGate.OPEN;

    /**
     * @param workers how many threads run turns; their publishers are the first ones
     * @param running makes a plan depend on the turns being let go, and says whether they are
     * @param terrain what a plan reads, for an owner that gets a signal once something missing is there
     * @param minY    the level's lowest block
     * @param maxY    the level's highest block
     */
    FallSimulation(Publications publications, int workers, TurnClock clock, Predicate<Plan> running,
                   BiFunction<Plan, TurnHandle, TerrainView> terrain, FallBlocks blocks, int minY, int maxY) {
        this.workers = new Worker[workers];
        for (int i = 0; i < workers; i++) {
            this.workers[i] = new Worker(publications.publisher(i), publications.newPlan(),
                    new FallMotion(minY, maxY));
        }
        this.clock = clock;
        this.running = running;
        this.terrain = terrain;
        this.blocks = blocks;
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

    FallBlocks blocks() {
        return this.blocks;
    }

    /**
     * For turns that begin from now on. One under way goes on with the old ones, so the falling blocks that have turns
     * must lose them afterwards.
     */
    void setBlocks(FallBlocks blocks) {
        this.blocks = blocks;
    }

    FallGate gate() {
        return this.gate;
    }

    /** For tests, from any thread. Turns that are under way may still pass the old one. */
    void setGate(FallGate gate) {
        this.gate = gate;
    }
}
