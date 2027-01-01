package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;

import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * What the turns of one level's mobs share. It knows neither the server nor the level, so that turns can be tested
 * without Minecraft.
 */
final class MobSimulation {
    /** What belongs to one worker: no two turns use it at the same time. */
    record Worker(Publisher publisher, Plan plan, MobMotion motion, MobContacts contacts,
                  ProjectionSurvey survey) {
    }

    private final Worker[] workers;
    private final MobCells cells;
    private final TurnClock clock;
    private final Predicate<Plan> running;
    private final BiFunction<Plan, TurnHandle, TerrainView> terrain;
    private volatile TurnGate gate = TurnGate.OPEN;

    /**
     * @param workers   how many threads run turns; their publishers are the first ones
     * @param running   makes a plan depend on the turns being let go, and says whether they are
     * @param terrain   what a plan reads, for an owner that gets a signal once something missing is there
     * @param responses what the server thread goes by, too, when it projects the mobs
     * @param cells     the level's, which its {@link PublishedMobs} change, too
     */
    MobSimulation(Publications publications, int workers, TurnClock clock, Predicate<Plan> running,
                  BiFunction<Plan, TurnHandle, TerrainView> terrain, GroundTable ground,
                  BlockResponses responses, MobCells cells) {
        this.workers = new Worker[workers];
        for (int i = 0; i < workers; i++) {
            this.workers[i] = new Worker(publications.publisher(i), publications.newPlan(), new MobMotion(ground),
                    new MobContacts(cells), new ProjectionSurvey(responses));
        }
        this.cells = cells;
        this.clock = clock;
        this.running = running;
        this.terrain = terrain;
    }

    Worker worker(int index) {
        return this.workers[index];
    }

    MobCells cells() {
        return this.cells;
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

    TurnGate gate() {
        return this.gate;
    }

    /** For tests, from any thread. Turns that are under way may still pass the old one. */
    void setGate(TurnGate gate) {
        this.gate = gate;
    }
}
