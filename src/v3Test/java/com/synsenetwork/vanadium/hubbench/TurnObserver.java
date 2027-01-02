package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.hubbench.MobStalls.WorkerTurns;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.runtime.CpuBudget;
import com.synsenetwork.vanadium.runtime.NumaPlacement;
import com.synsenetwork.vanadium.turn.PoolUsage;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The turns of v3: those of the animals, which {@link MobStalls} counts and holds, of all hoppers
 * in the level and of generation, and how long all turns of the server waited for a worker. Server thread, except for
 * the gate and {@link #progress}.
 *
 * <p>With {@code hub.survival=true} it also has {@link EntityVisits} count what the host does for each type of entity.
 */
final class TurnObserver implements HubObserver, TurnGate {
    /**
     * What v3 has done up to one moment.
     *
     * @param remoteTurns {@link #remoteTurns} of the server's pool
     */
    private record Totals(long slot, long drafts, Map<WorkerTurns, Long> workerTurns, long installedTransfers,
                          long refusedTransfers, GenerationTurns.Progress structures,
                          GenerationTurns.Progress references, GenerationTurns.Progress biomes,
                          GenerationTurns.Progress terrain, PoolUsage usage,
                          @Nullable Map<TurnPriority, Long> remoteTurns) {
    }

    /** For the visits that are timed. Any number does. */
    private static final long SAMPLING_SEED = 42;

    private final MinecraftServer server;
    private final VanadiumServer vanadium;
    private final WorldSimulation simulation;
    private final Hub hub;
    private final HubSettings settings;
    private final MobStalls stalls;

    /** Those of all levels in the measured time, or null without the survival workload. */
    private final @Nullable EntityVisits entityVisits;

    /** Only the server thread writes it. */
    private volatile long ticks;

    /** The measured time's, null before its beginning and its end. */
    private @Nullable Totals before;
    private @Nullable Totals after;

    TurnObserver(ServerLevel level, Hub hub, HubSettings settings) {
        this.server = level.getServer();
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        this.simulation = Objects.requireNonNull(WorldSimulation.of(level), "Vanadium does not simulate the hub");
        this.hub = hub;
        this.settings = settings;
        this.stalls = new MobStalls(hub.mobs(), settings.stallMillis(), settings.stallEveryMillis(), this::progress);
        this.entityVisits = settings.survival()
                ? new EntityVisits(BuiltInRegistries.ENTITY_TYPE.size(), System::nanoTime, SAMPLING_SEED) : null;
        this.simulation.mobs().setGate(this);
        // It waits for the held turn.
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(HubBenchRun.RELEASE, VanadiumMod.STOP_TURNS);
    }

    /** What a held turn compares. Any thread. */
    private MobStalls.Progress progress() {
        return new MobStalls.Progress(this.ticks, this.simulation.machines().installedTransfers(),
                this.vanadium.generation().progress(Step.TERRAIN).finished());
    }

    @Override
    public void drafted(UUID mob, Vec3 published, Vec3 planned) {
        this.stalls.drafted(mob, published, planned);
    }

    @Override
    public void published(UUID mob) {
        this.stalls.published(mob);
    }

    @Override
    public String platform() {
        return "Vanadium v3";
    }

    @Override
    public MobStalls stalls() {
        return this.stalls;
    }

    @Override
    public void describe(JsonObject environment) {
        CpuBudget budget = CpuBudget.detect();
        environment.addProperty("physicalCores", budget.cores());
        environment.addProperty("workers", budget.workers());
        environment.addProperty("backgroundWorkers", budget.backgroundWorkers());

        NumaPlacement placement = this.vanadium.placement();
        if (placement != null) {
            environment.add("placement", reportPlacement(placement));
        }
    }

    /** The CPU and the NUMA node of each worker, in the order of the workers. */
    private static JsonObject reportPlacement(NumaPlacement placement) {
        JsonArray cpus = new JsonArray();
        JsonArray nodes = new JsonArray();
        for (int worker = 0; worker < placement.workerCount(); worker++) {
            cpus.add(placement.cpu(worker));
            nodes.add(placement.node(worker));
        }

        JsonObject json = new JsonObject();
        json.add("workerCpus", cpus);
        json.add("workerNodes", nodes);
        return json;
    }

    @Override
    public void endTick() {
        this.ticks = this.ticks + 1;
    }

    @Override
    public void begin() {
        for (HubMob mob : this.hub.mobs().values()) {
            mob.turnsBefore = mob.turns.get();
        }
        this.before = this.totals();
        this.countVisits(this.entityVisits);
    }

    @Override
    public void end() {
        this.countVisits(null);
        this.after = this.totals();
    }

    /** Both ends of the measured time are between two ticks. */
    private void countVisits(@Nullable EntityVisits visits) {
        for (ServerLevel level : this.server.getAllLevels()) {
            ((EntityVisitsAccess) level).vanadium$setEntityVisits(visits);
        }
    }

    private Totals totals() {
        Map<WorkerTurns, Long> workerTurns = new HashMap<>();
        long drafts = 0;
        for (WorkerTurns worker : this.stalls.workers()) {
            drafts += worker.drafts();
            workerTurns.put(worker, worker.turns());
        }
        GenerationTurns generation = this.vanadium.generation();
        return new Totals(this.vanadium.clock().slot(), drafts, workerTurns,
                this.simulation.machines().installedTransfers(), this.simulation.machines().refusedTransfers(),
                generation.progress(Step.STRUCTURES), generation.progress(Step.REFERENCES),
                generation.progress(Step.BIOMES), generation.progress(Step.TERRAIN),
                this.vanadium.turns().usage(), remoteTurns(this.vanadium.turns()));
    }

    /**
     * By priority, the turns that have begun on another NUMA node than their owner's home, or null if the workers
     * have no places. Visible for tests.
     */
    static @Nullable Map<TurnPriority, Long> remoteTurns(TurnPool pool) {
        if (!pool.isPlaced()) {
            return null;
        }

        Map<TurnPriority, Long> remoteTurns = new EnumMap<>(TurnPriority.class);
        for (TurnPriority priority : TurnPriority.values()) {
            remoteTurns.put(priority, pool.remoteTurns(priority));
        }
        return remoteTurns;
    }

    @Override
    public void report(JsonObject result) {
        Totals from = Objects.requireNonNull(this.before);
        Totals to = Objects.requireNonNull(this.after);
        this.reportMobs(result.getAsJsonObject("mobs"), from, to);
        JsonObject machines = result.getAsJsonObject("machines");
        machines.addProperty("transfersByTurns", to.installedTransfers - from.installedTransfers);
        machines.addProperty("refusedTransfers", to.refusedTransfers - from.refusedTransfers);
        JsonObject generation = result.getAsJsonObject("generation");
        generation.add("structures", reportStep(from.structures, to.structures));
        generation.add("references", reportStep(from.references, to.references));
        generation.add("biomes", reportStep(from.biomes, to.biomes));
        generation.add("terrain", reportStep(from.terrain, to.terrain));
        result.add("turnWaits", reportWaits(to.usage.since(from.usage)));
        if (this.entityVisits != null) {
            result.add("entityVisits", this.entityVisits.report(
                    type -> BuiltInRegistries.ENTITY_TYPE.getKey(BuiltInRegistries.ENTITY_TYPE.byId(type)).toString()));
        }
        if (from.remoteTurns != null && to.remoteTurns != null) {
            result.add("remoteTurns", reportRemoteTurns(from.remoteTurns, to.remoteTurns));
        }
    }

    /** The coverage is the share of all turns that the animals could have had, one for each slot of the clock. */
    private void reportMobs(JsonObject json, Totals from, Totals to) {
        JsonObject workers = new JsonObject();
        long turns = 0;
        for (Map.Entry<WorkerTurns, Long> worker : to.workerTurns.entrySet()) {
            long done = worker.getValue() - from.workerTurns.getOrDefault(worker.getKey(), 0L);
            workers.addProperty(worker.getKey().worker(), done);
            turns += done;
        }

        Distribution perMob = new Distribution();
        int without = 0;
        for (HubMob mob : this.hub.mobs().values()) {
            if (mob.turnsBefore >= 0) {
                int done = mob.turns.get() - mob.turnsBefore;
                perMob.add(done);
                without += done == 0 ? 1 : 0;
            }
        }

        long slots = to.slot - from.slot;
        json.addProperty("clockSlots", slots);
        json.addProperty("drafts", to.drafts - from.drafts);
        json.addProperty("turns", turns);
        json.addProperty("turnCoverage", slots == 0 ? 0 : (double) turns / slots / this.settings.mobs());
        json.add("turnsPerSurvivingMob", perMob.counts());
        json.addProperty("survivingMobsWithoutTurns", without);
        json.add("turnsByWorker", workers);
    }

    private static JsonObject reportStep(GenerationTurns.Progress from, GenerationTurns.Progress to) {
        JsonObject json = new JsonObject();
        json.addProperty("submitted", to.submitted() - from.submitted());
        json.addProperty("finishedByTurns", to.finished() - from.finished());
        json.addProperty("outstandingAtTheEnd", to.outstanding());
        return json;
    }

    /**
     * By priority, how long the owners of the turns that began had waited for a worker. Visible for tests.
     *
     * @param usage the measured time's. A wait that isn't over at its end is missing
     */
    static JsonObject reportWaits(PoolUsage usage) {
        JsonObject json = new JsonObject();
        for (TurnPriority priority : TurnPriority.values()) {
            JsonObject waits = new JsonObject();
            long begun = usage.begunTurns(priority);
            waits.addProperty("turnsBegun", begun);
            if (begun > 0) {
                waits.addProperty("p50Ms", Distribution.roundedMillis(usage.delayQuantile(priority, 0.5)));
                waits.addProperty("p95Ms", Distribution.roundedMillis(usage.delayQuantile(priority, 0.95)));
                waits.addProperty("p99Ms", Distribution.roundedMillis(usage.delayQuantile(priority, 0.99)));
                waits.addProperty("maxMs", Distribution.roundedMillis(usage.delayQuantile(priority, 1)));
                waits.addProperty("awayShare", Math.round(usage.awayShare(priority) * 1e3) / 1e3);
            }
            json.add(priority.name().toLowerCase(Locale.ROOT), waits);
        }
        return json;
    }

    /** By priority, what was added to {@link #remoteTurns} in the measured time. Visible for tests. */
    static JsonObject reportRemoteTurns(Map<TurnPriority, Long> from, Map<TurnPriority, Long> to) {
        JsonObject json = new JsonObject();
        for (TurnPriority priority : TurnPriority.values()) {
            json.addProperty(priority.name().toLowerCase(Locale.ROOT), to.get(priority) - from.get(priority));
        }
        return json;
    }

    @Override
    public void checkWorked(JsonObject result) {
        check(this.stalls.workers().stream().anyMatch(worker -> worker.turns() > 0), "no animal had a turn");
        check(this.settings.stallMillis() == 0 || this.stalls.count() > 0, "no turn was held");
        check(result.getAsJsonObject("machines").get("transfersByTurns").getAsLong() > 0,
                "no hopper of the level had a turn");
        check(!this.settings.explore() || result.getAsJsonObject("generation").getAsJsonObject("terrain")
                .get("finishedByTurns").getAsLong() > 0, "no turn generated terrain");
    }
}
