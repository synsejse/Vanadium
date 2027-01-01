package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * What the {@link AreaScout}s of one level share: the captured terrain, and for each worker the search that it finds
 * packs with. Turns on different workers never touch the same search.
 */
final class PackFinder {
    /**
     * One worker's.
     *
     * @param plan only there to read the terrain. It is never published: the host asks the live level about each site
     *             again, whatever has changed meanwhile
     */
    private record Tools(PackSearch search, Plan plan, TerrainView terrain) {
    }

    private final List<Tools> tools = new ArrayList<>();
    private volatile ScoutGate gate = ScoutGate.OPEN;

    /** @param terrain what a plan may read, for as long as the plan is used */
    PackFinder(Publications publications, int workers, Function<Plan, TerrainView> terrain,
               SpawnMaterials materials) {
        for (int i = 0; i < workers; i++) {
            Plan plan = publications.newPlan();
            this.tools.add(new Tools(new PackSearch(materials), plan, terrain.apply(plan)));
        }
    }

    /** Any thread. */
    void setGate(ScoutGate gate) {
        this.gate = gate;
    }

    ScoutGate gate() {
        return this.gate;
    }

    /** {@link PackSearch#search} on that worker. */
    boolean find(SpawnStart start, int worker, List<SpawnSite[]> packs) {
        Tools own = this.tools.get(worker);
        boolean complete = own.search.search(start, own.terrain, packs);
        // Lets go of the images. A plan for all starts of an area could also get too large.
        own.plan.clear();
        return complete;
    }
}
