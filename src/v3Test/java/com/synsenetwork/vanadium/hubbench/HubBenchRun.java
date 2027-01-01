package com.synsenetwork.vanadium.hubbench;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.hubbench.MobStalls.WorkerTurns;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A run of {@link HubBench}: the square is built, everyone joins and takes their place, the animals come, and after a
 * warm-up follows the measured time. Each phase but the timed ones ends with its condition, which is asked at the end
 * of every tick. Server thread, except for {@link #progress}.
 */
final class HubBenchRun {
    private static final Path RESULT = Path.of("hub.json");

    /** What the ticks are for. The limits only end a run that is stuck. */
    private enum Phase {
        LOAD(Duration.ofMinutes(2)),
        JOIN(Duration.ofMinutes(3)),
        PLACE(Duration.ofMinutes(1)),
        FILL(Duration.ofMinutes(1)),
        WARMUP(Duration.ofHours(1)),
        MEASURE(Duration.ofHours(2)),
        DRAIN(Duration.ofMinutes(1)),
        DONE(Duration.ofHours(1));

        private final Duration limit;

        Phase(Duration limit) {
            this.limit = limit;
        }
    }

    /** From one look for something to hit to the next, for each player. */
    private static final int AIM_TICKS = 20;

    /** How long the last actions may wait for their answers, which are missing in the result after that. */
    private static final Duration DRAIN_TIME = Duration.ofSeconds(10);

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    /** In chunks. The explorer flies on only while this one is there. */
    private static final int CHUNKS_AHEAD = 2;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_hub_bench", "release");

    /** What has been done up to one moment. */
    private record Totals(long nanos, long slot, int tick, long hits, long kills, long brokenGrass, long clockChanges,
                          long installedTransfers, long refusedTransfers, GenerationTurns.Progress biomes,
                          GenerationTurns.Progress terrain, long exploredChunks, long drafts,
                          Map<WorkerTurns, Long> workerTurns,
                          ProcessUsage usage) {
    }

    private final MinecraftServer server;
    private final HubSettings settings;
    private final VanadiumServer vanadium;
    private final WorldSimulation simulation;
    private final ServerLevel level;
    private final ServerLevel nether;
    private final Hub hub;
    private final MobStalls stalls;
    private final HubPlayers players;

    private Phase phase = Phase.LOAD;
    private long phaseStart;

    /** Only the server thread writes it. */
    private volatile long ticks;

    /** By players, since the start. */
    private long hits;
    private long kills;

    /** New chunks of the Nether, since the start. */
    private long exploredChunks;

    /** The measured time's. */
    private final Distribution tickTimes = new Distribution();
    private final Distribution cadence = new Distribution();
    private final Distribution fixtureTimes = new Distribution();
    private long lastTickEnd;
    private @Nullable Totals before;

    /** The result of everything but the clients and the stalls, which may not be over when the time is. */
    private @Nullable JsonObject measured;

    HubBenchRun(MinecraftServer server, HubSettings settings) {
        this.server = server;
        this.settings = settings;
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        this.level = server.overworld();
        this.simulation = Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the hub");
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the Nether");
        this.hub = new Hub(this.level, settings.mobs(), settings.hubPlayers());
        this.stalls = new MobStalls(this.hub.mobs(), settings.stallMillis(), settings.stallEveryMillis(),
                this::progress);
        this.players = new HubPlayers(server, this.stalls, this.hub.homes(), settings.explore());
    }

    /** What a held turn compares. Any thread. */
    private MobStalls.Progress progress() {
        return new MobStalls.Progress(this.ticks, this.simulation.machines().installedTransfers(),
                this.vanadium.generation().progress(Step.TERRAIN).finished());
    }

    void start() {
        GameRules rules = this.level.getGameRules();
        rules.set(GameRules.SPAWN_MOBS, false, this.server);
        rules.set(GameRules.ADVANCE_TIME, false, this.server);
        rules.set(GameRules.ADVANCE_WEATHER, false, this.server);
        this.simulation.mobs().setGate(this.stalls);
        this.hub.load();
        if (this.settings.explore()) {
            this.nether.getChunkSource().updateChunkForced(explorerChunk(), true);
        }

        ServerLivingEntityEvents.AFTER_DAMAGE.register((_, source, _, _, _) ->
                this.hits += source.getEntity() instanceof ServerPlayer ? 1 : 0);
        ServerLivingEntityEvents.AFTER_DEATH.register((_, source) ->
                this.kills += source.getEntity() instanceof ServerPlayer ? 1 : 0);
        ServerChunkEvents.CHUNK_LOAD.register((level, _, generated) -> {
            if (generated && level == this.nether) {
                this.exploredChunks++;
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.players.close());

        this.phaseStart = System.nanoTime();
        ServerTickEvents.END_SERVER_TICK.register(_ -> this.endTick());
    }

    /** Also when the run has failed. */
    private void release() {
        this.stalls.release();
        this.players.stop();
    }

    private void endTick() {
        if (this.phase == Phase.DONE) {
            return;
        }

        long now = System.nanoTime();
        this.ticks = this.ticks + 1;
        this.players.checkRunning();
        boolean measuring = this.phase == Phase.MEASURE;
        if (measuring) {
            long[] times = this.server.getTickTimesNanos();
            this.tickTimes.add(times[this.server.getTickCount() % times.length]);
            this.cadence.add(now - this.lastTickEnd);
        }
        this.lastTickEnd = now;

        switch (this.phase) {
            case LOAD -> this.load();
            case JOIN -> this.join();
            case PLACE -> this.awaitPlaces();
            case FILL -> this.fill();
            case WARMUP, MEASURE, DRAIN -> this.keepUp(now);
            case DONE -> {
            }
        }
        check(now - this.phaseStart < this.phase.limit.toNanos(),
                () -> "the hub is not ready after " + this.phase.limit.toSeconds() + " s of " + this.phase);
        if (measuring && this.phase == Phase.MEASURE) {
            this.fixtureTimes.add(System.nanoTime() - now);
        }
    }

    private void next(Phase phase) {
        long now = System.nanoTime();
        System.out.println("HUB_BENCH_PHASE done=" + this.phase + " elapsedMs=" + (now - this.phaseStart) / 1_000_000
                + " next=" + phase);
        this.phase = phase;
        this.phaseStart = now;
    }

    private void load() {
        if (this.hub.isLoaded() && (!this.settings.explore() || this.isNetherLoaded(explorerChunk()))) {
            this.hub.build();
            this.next(Phase.JOIN);
        }
    }

    private static ChunkPos explorerChunk() {
        return ChunkPos.containing(BlockPos.containing(Explorer.START));
    }

    private boolean isNetherLoaded(ChunkPos chunk) {
        return this.nether.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null;
    }

    /** One login per tick, like a busy server's restart. */
    private void join() {
        if (this.players.connectNext() || !this.players.areReady()) {
            return;
        }

        for (HubPlayer player : this.players.inHub()) {
            this.place(player.name(), this.level, player.home());
        }
        if (this.settings.explore()) {
            this.place(Explorer.NAME, this.nether, Explorer.START);
        }
        this.next(Phase.PLACE);
    }

    private void place(String name, ServerLevel level, Vec3 to) {
        ServerPlayer player = this.player(name);
        check(player.gameMode() == GameType.SURVIVAL, name + " is not in survival mode");
        // A long run must not end in hunger.
        player.addEffect(new MobEffectInstance(MobEffects.SATURATION, MobEffectInstance.INFINITE_DURATION, 0, false,
                false));
        check(player.teleportTo(level, to.x, to.y, to.z, Set.of(), 0, 0, false), name + " was not placed");
    }

    private ServerPlayer player(String name) {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(name), name);
    }

    private void awaitPlaces() {
        if (!this.players.areReady()) {
            return;
        }
        for (HubPlayer player : this.players.inHub()) {
            if (player.view().placement().position().distanceTo(player.home()) > SAME_PLACE) {
                return;
            }
        }
        Explorer explorer = this.players.explorer();
        if (explorer != null) {
            if (explorer.view().placement().position().distanceTo(Explorer.START) > SAME_PLACE) {
                return;
            }
            // From now on the player keeps the terrain there.
            this.nether.getChunkSource().updateChunkForced(explorerChunk(), false);
        }
        this.next(Phase.FILL);
    }

    private void fill() {
        if (this.hub.fill()) {
            this.players.start();
            this.next(Phase.WARMUP);
        }
    }

    private void keepUp(long now) {
        this.hub.endTick();
        this.aim();
        Explorer explorer = this.players.explorer();
        if (explorer != null) {
            ChunkPos chunk = this.player(Explorer.NAME).chunkPosition();
            explorer.allow(this.isNetherLoaded(new ChunkPos(chunk.x() + CHUNKS_AHEAD, chunk.z())));
        }

        long elapsed = now - this.phaseStart;
        switch (this.phase) {
            case WARMUP -> {
                if (elapsed >= Duration.ofSeconds(this.settings.warmupSeconds()).toNanos()) {
                    this.beginMeasuring();
                }
            }
            case MEASURE -> {
                if (elapsed >= Duration.ofSeconds(this.settings.seconds()).toNanos()) {
                    this.fixtureTimes.add(System.nanoTime() - now);
                    this.endMeasuring();
                }
            }
            case DRAIN -> {
                boolean settled = this.stalls.isStopped() && this.players.isDrained();
                if (settled || elapsed >= DRAIN_TIME.toNanos()) {
                    this.finish();
                }
            }
            default -> throw new IllegalStateException("nobody plays during " + this.phase);
        }
    }

    /** A twentieth of the players in each tick, so the search for animals stays small. */
    private void aim() {
        List<HubPlayer> inHub = this.players.inHub();
        for (int i = this.server.getTickCount() % AIM_TICKS; i < inHub.size(); i += AIM_TICKS) {
            HubPlayer player = inHub.get(i);
            player.aim(this.hub.targetNear(this.player(player.name())));
        }
    }

    private void beginMeasuring() {
        for (HubMob mob : this.hub.mobs().values()) {
            mob.turnsBefore = mob.turns.get();
        }
        this.before = this.totals();
        this.next(Phase.MEASURE);
        this.lastTickEnd = this.phaseStart;
        this.players.enter(HubPlayers.Stage.MEASURE);
        this.stalls.begin();
    }

    private Totals totals() {
        Map<WorkerTurns, Long> workerTurns = new HashMap<>();
        long drafts = 0;
        for (WorkerTurns worker : this.stalls.workers()) {
            drafts += worker.drafts();
            workerTurns.put(worker, worker.turns());
        }
        GenerationTurns generation = this.vanadium.generation();
        return new Totals(System.nanoTime(), this.vanadium.clock().slot(), this.server.getTickCount(), this.hits,
                this.kills, this.hub.brokenGrass(), this.hub.clockChanges(),
                this.simulation.machines().installedTransfers(), this.simulation.machines().refusedTransfers(),
                generation.progress(Step.BIOMES), generation.progress(Step.TERRAIN), this.exploredChunks, drafts,
                workerTurns, ProcessUsage.now());
    }

    private void endMeasuring() {
        this.measured = this.report(Objects.requireNonNull(this.before), this.totals());
        this.stalls.stop();
        this.players.enter(HubPlayers.Stage.DRAIN);
        this.next(Phase.DRAIN);
    }

    private JsonObject report(Totals from, Totals to) {
        JsonObject json = new JsonObject();
        json.addProperty("measuredSeconds", Distribution.roundedMillis(to.nanos - from.nanos) / 1e3);

        JsonObject host = new JsonObject();
        host.addProperty("ticks", to.tick - from.tick);
        host.add("mspt", this.tickTimes.millis());
        host.add("tickEndToTickEnd", this.cadence.millis());
        host.add("fixtureAfterTick", this.fixtureTimes.millis());
        json.add("host", host);
        json.add("mobs", this.reportMobs(from, to));

        JsonObject survival = new JsonObject();
        survival.addProperty("hits", to.hits - from.hits);
        survival.addProperty("kills", to.kills - from.kills);
        survival.addProperty("grassBroken", to.brokenGrass - from.brokenGrass);
        json.add("survival", survival);

        JsonObject machines = new JsonObject();
        machines.addProperty("hoppers", this.hub.hoppers());
        machines.addProperty("transfersByTurns", to.installedTransfers - from.installedTransfers);
        machines.addProperty("refusedTransfers", to.refusedTransfers - from.refusedTransfers);
        machines.addProperty("redstoneClockChanges", to.clockChanges - from.clockChanges);
        json.add("machines", machines);

        JsonObject generation = new JsonObject();
        generation.add("biomes", reportStep(from.biomes, to.biomes));
        generation.add("terrain", reportStep(from.terrain, to.terrain));
        generation.addProperty("newNetherChunks", to.exploredChunks - from.exploredChunks);
        json.add("generation", generation);
        json.add("usage", to.usage.since(from.usage));
        return json;
    }

    /** The coverage is the share of all turns that the animals could have had, one for each slot of the clock. */
    private JsonObject reportMobs(Totals from, Totals to) {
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
        JsonObject json = new JsonObject();
        json.addProperty("clockSlots", slots);
        json.addProperty("drafts", to.drafts - from.drafts);
        json.addProperty("turns", turns);
        json.addProperty("turnCoverage", slots == 0 ? 0 : (double) turns / slots / this.settings.mobs());
        json.add("turnsPerSurvivingMob", perMob.counts());
        json.addProperty("survivingMobsWithoutTurns", without);
        json.addProperty("idleAtTheEnd", this.hub.idleAnimals());
        json.add("turnsByWorker", workers);
        return json;
    }

    private static JsonObject reportStep(GenerationTurns.Progress from, GenerationTurns.Progress to) {
        JsonObject json = new JsonObject();
        json.addProperty("submitted", to.submitted() - from.submitted());
        json.addProperty("finishedByTurns", to.finished() - from.finished());
        json.addProperty("outstandingAtTheEnd", to.outstanding());
        return json;
    }

    private void finish() {
        boolean settled = this.stalls.isStopped();
        this.release();
        this.players.checkRunning();

        JsonObject result = new JsonObject();
        result.addProperty("date", Instant.now().toString());
        result.add("environment", ProcessUsage.environment());
        result.add("workload", this.reportWorkload());
        Objects.requireNonNull(this.measured).entrySet().forEach(entry -> result.add(entry.getKey(), entry.getValue()));
        // A turn that is still held writes its figures meanwhile.
        check(settled, "a stall did not end");
        result.add("stalls", this.stalls.report());
        result.add("clients", this.players.report());
        Explorer explorer = this.players.explorer();
        if (explorer != null) {
            result.add("explorer", explorer.report());
        }
        this.checkWorked(result);

        try {
            Files.writeString(RESULT, new GsonBuilder().setPrettyPrinting().create().toJson(result) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.next(Phase.DONE);
        LiveServer.finish(() -> {
            check(this.players.areReady(), "a player is not in the game any more");
            this.hub.checkHoppers();
        });
    }

    private JsonObject reportWorkload() {
        JsonObject json = new JsonObject();
        json.addProperty("hubPlayers", this.settings.hubPlayers());
        json.addProperty("explorers", this.settings.explore() ? 1 : 0);
        json.addProperty("mobs", this.settings.mobs());
        json.addProperty("hubRadius", this.hub.radius());
        json.addProperty("seed", this.level.getSeed());
        json.addProperty("viewDistance", this.server.getPlayerList().getViewDistance());
        json.addProperty("simulationDistance", this.server.getPlayerList().getSimulationDistance());
        json.addProperty("warmupSeconds", this.settings.warmupSeconds());
        json.addProperty("seconds", this.settings.seconds());
        json.addProperty("stallMillis", this.settings.stallMillis());
        json.addProperty("stallEveryMillis", this.settings.stallEveryMillis());
        return json;
    }

    /** A run that didn't do the work has no result, however good its times are. Says nothing about how fast it was. */
    private void checkWorked(JsonObject result) {
        JsonObject machines = result.getAsJsonObject("machines");
        check(this.stalls.workers().stream().anyMatch(worker -> worker.turns() > 0), "no animal had a turn");
        check(this.settings.stallMillis() == 0 || this.stalls.count() > 0, "no turn was held");
        check(machines.get("transfersByTurns").getAsLong() > 0, "no hopper had a turn");
        check(machines.get("redstoneClockChanges").getAsLong() > 0, "the redstone stood still");
        check(result.getAsJsonObject("survival").get("grassBroken").getAsLong() > 0, "nobody broke any grass");
        check(!this.settings.explore() || result.getAsJsonObject("generation").getAsJsonObject("terrain")
                .get("finishedByTurns").getAsLong() > 0, "no turn generated terrain");
    }
}
