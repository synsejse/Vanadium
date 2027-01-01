package com.synsenetwork.vanadium.hubbench;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.LiveServer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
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
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A run of {@link HubBench} or {@link HubBaseline}: the square is built, everyone joins and takes their place, the
 * animals come, and after a warm-up follows the measured time. Each phase but the timed ones ends with its condition,
 * which is asked at the end of every tick. What depends on the server that is measured is its {@link HubObserver}'s.
 * Server thread.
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

    /** In chunks. An explorer flies on only while this one is there. */
    private static final int CHUNKS_AHEAD = 2;

    /** When the server stops, before the mods do. */
    static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_hub_bench", "release");

    /** What has been done up to one moment. */
    private record Totals(long nanos, int tick, long hits, long kills, long brokenGrass, long clockChanges,
                          long cooldownRestarts, long exploredChunks, ProcessUsage usage) {
    }

    private final MinecraftServer server;
    private final HubSettings settings;
    private final ServerLevel level;
    private final ServerLevel nether;
    private final Hub hub;
    private final HubObserver observer;

    /** The observer's, null where no turn can be held. */
    private final @Nullable MobStalls stalls;
    private final HubPlayers players;

    /** What else goes on, or null for the hub alone. */
    private final @Nullable Survival survival;

    /** One for each of the explorers, in their order. */
    private final List<ExplorerProgress> exploration;

    private Phase phase = Phase.LOAD;
    private long phaseStart;

    /** By players, since the start. Entities are hurt on v2's workers, too. */
    private final LongAdder hits = new LongAdder();
    private final LongAdder kills = new LongAdder();

    /** New chunks of the Nether, since the start. */
    private final LongAdder exploredChunks = new LongAdder();

    /** The measured time's. */
    private final Distribution tickTimes = new Distribution();
    private final Distribution cadence = new Distribution();
    private final Distribution fixtureTimes = new Distribution();
    private long lastTickEnd;
    private @Nullable Totals before;

    /** The result of everything but the clients and the stalls, which may not be over when the time is. */
    private @Nullable JsonObject measured;

    private HubBenchRun(MinecraftServer server, HubSettings settings, HubObserver.Factory observer) {
        this.server = server;
        this.settings = settings;
        this.level = server.overworld();
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the Nether");
        this.hub = new Hub(this.level, settings.mobs(), settings.hubPlayers());
        this.observer = observer.observe(this.level, this.hub, settings);
        this.stalls = this.observer.stalls();
        List<ExplorerRoute> routes = ExplorerRoute.of(settings.explorers());
        this.players = new HubPlayers(server, this.stalls, this.hub.homes(), routes, settings.survival());
        this.survival = settings.survival() ? new Survival((DedicatedServer) server, this.level, this.hub) : null;
        this.exploration = routes.stream().map(ExplorerProgress::new).toList();
    }

    /** Takes this process's turn, and runs the benchmark once the server has started. From the mod's entry point. */
    static void launch(HubObserver.Factory observer) {
        LiveServer.takeTurn();
        if (Boolean.getBoolean("vanadium.live.jfr")) {
            LiveServer.record();
        }

        ServerLifecycleEvents.SERVER_STARTED.register(server ->
                new HubBenchRun(server, HubSettings.ofRun(), observer).start());
    }

    private void start() {
        GameRules rules = this.level.getGameRules();
        rules.set(GameRules.SPAWN_MOBS, false, this.server);
        rules.set(GameRules.ADVANCE_TIME, false, this.server);
        rules.set(GameRules.ADVANCE_WEATHER, false, this.server);
        this.hub.load();
        for (ExplorerProgress explorer : this.exploration) {
            this.nether.getChunkSource().updateChunkForced(explorer.route().startChunk(), true);
        }
        if (this.survival != null) {
            this.survival.load();
        }

        ServerLivingEntityEvents.AFTER_DAMAGE.register((_, source, _, _, _) -> {
            if (source.getEntity() instanceof ServerPlayer) {
                this.hits.increment();
            }
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((_, source) -> {
            if (source.getEntity() instanceof ServerPlayer) {
                this.kills.increment();
            }
        });
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> {
            if (generated && level == this.nether) {
                this.exploredChunks.increment();
                this.exploration.forEach(explorer -> explorer.noteGenerated(chunk.getPos()));
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, Event.DEFAULT_PHASE);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.players.close());

        this.phaseStart = System.nanoTime();
        ServerTickEvents.END_SERVER_TICK.register(_ -> this.endTick());
    }

    /** Also when the run has failed. */
    private void release() {
        if (this.stalls != null) {
            this.stalls.release();
        }
        this.players.stop();
    }

    private void endTick() {
        if (this.phase == Phase.DONE) {
            return;
        }

        long now = System.nanoTime();
        this.observer.endTick();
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
        if (!this.hub.isLoaded() || this.survival != null && !this.survival.isLoaded()) {
            return;
        }
        for (ExplorerProgress explorer : this.exploration) {
            if (!this.isNetherLoaded(explorer.route().startChunk())) {
                return;
            }
        }

        this.hub.build();
        if (this.survival != null) {
            this.survival.build();
        }
        this.next(Phase.JOIN);
    }

    private boolean isNetherLoaded(ChunkPos chunk) {
        return this.nether.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null;
    }

    /** One login per tick, like a busy server's restart. */
    private void join() {
        if (this.players.connectNext() || !this.players.areReady()) {
            return;
        }
        Visitor visitor = this.players.visitor();
        if (visitor != null && !visitor.isReady()) {
            return;
        }

        for (HubPlayer player : this.players.inHub()) {
            this.place(player.name(), this.level, player.home());
        }
        for (Explorer explorer : this.players.explorers()) {
            this.place(explorer.route().name(), this.nether, explorer.route().start());
        }
        if (this.survival != null) {
            this.place(Visitor.NAME, this.level, this.survival.visitorHome());
        }
        this.next(Phase.PLACE);
    }

    private void place(String name, ServerLevel level, Vec3 to) {
        ServerPlayer player = this.player(name);
        check(player.gameMode() == GameType.SURVIVAL, name + " is not in survival mode");
        // A long run must not end in hunger.
        player.addEffect(new MobEffectInstance(MobEffects.SATURATION, MobEffectInstance.INFINITE_DURATION, 0, false,
                false));
        if (this.survival != null) {
            this.survival.protect(player);
        }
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
        for (Explorer explorer : this.players.explorers()) {
            if (explorer.view().placement().position().distanceTo(explorer.route().start()) > SAME_PLACE) {
                return;
            }
        }
        Visitor visitor = this.players.visitor();
        if (visitor != null && this.survival != null && (!visitor.isReady()
                || visitor.view().placement().position().distanceTo(this.survival.visitorHome()) > SAME_PLACE)) {
            return;
        }

        // From now on the players keep the terrain there.
        for (Explorer explorer : this.players.explorers()) {
            this.nether.getChunkSource().updateChunkForced(explorer.route().startChunk(), false);
        }
        this.next(Phase.FILL);
    }

    private void fill() {
        if (this.hub.fill()) {
            if (this.survival != null) {
                this.survival.start();
            }
            this.players.start();
            this.next(Phase.WARMUP);
        }
    }

    private void keepUp(long now) {
        this.hub.endTick();
        this.aim();
        this.watchExplorers(now);
        if (this.survival != null) {
            this.survival.endTick(now);
        }
        Visitor visitor = this.players.visitor();
        if (visitor != null) {
            visitor.notePresence(this.server.getPlayerList().getPlayerByName(Visitor.NAME) != null);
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
                if (this.holdsNoTurn() && this.players.isDrained() || elapsed >= DRAIN_TIME.toNanos()) {
                    this.finish();
                }
            }
            default -> throw new IllegalStateException("nobody plays during " + this.phase);
        }
    }

    /** Lets each explorer fly on while the terrain ahead is there. */
    private void watchExplorers(long now) {
        List<Explorer> explorers = this.players.explorers();
        for (int i = 0; i < explorers.size(); i++) {
            ExplorerProgress progress = this.exploration.get(i);
            ServerPlayer player = this.player(progress.route().name());
            boolean terrainAhead =
                    this.isNetherLoaded(progress.route().ahead(player.chunkPosition(), CHUNKS_AHEAD));
            explorers.get(i).allow(terrainAhead);
            if (this.phase == Phase.MEASURE) {
                progress.endTick(player.position(), terrainAhead,
                        this.nether.isPositionEntityTicking(player.blockPosition()), now);
            }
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
        this.observer.begin();
        this.before = this.totals();
        this.next(Phase.MEASURE);
        this.lastTickEnd = this.phaseStart;
        for (ExplorerProgress explorer : this.exploration) {
            explorer.begin(this.player(explorer.route().name()).position(), this.phaseStart);
        }
        if (this.survival != null) {
            this.survival.begin(this.phaseStart, Duration.ofSeconds(this.settings.seconds()));
        }
        this.players.enter(HubPlayers.Stage.MEASURE);
        if (this.stalls != null) {
            this.stalls.begin();
        }
    }

    /** Whether none is held, and none will be. */
    private boolean holdsNoTurn() {
        return this.stalls == null || this.stalls.isStopped();
    }

    private Totals totals() {
        return new Totals(System.nanoTime(), this.server.getTickCount(), this.hits.sum(), this.kills.sum(),
                this.hub.brokenGrass(), this.hub.clockChanges(), this.hub.cooldownRestarts(),
                this.exploredChunks.sum(), ProcessUsage.now());
    }

    private void endMeasuring() {
        this.observer.end();
        this.measured = this.report(Objects.requireNonNull(this.before), this.totals());
        long now = System.nanoTime();
        this.exploration.forEach(explorer -> explorer.end(now));
        if (this.survival != null) {
            this.measured.add("activity", this.survival.report());
        }
        if (this.stalls != null) {
            this.stalls.stop();
        }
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

        JsonObject mobs = new JsonObject();
        mobs.addProperty("idleAtTheEnd", this.hub.idleAnimals());
        json.add("mobs", mobs);

        JsonObject survival = new JsonObject();
        survival.addProperty("hits", to.hits - from.hits);
        survival.addProperty("kills", to.kills - from.kills);
        survival.addProperty("grassBroken", to.brokenGrass - from.brokenGrass);
        json.add("survival", survival);

        JsonObject machines = new JsonObject();
        machines.addProperty("hoppers", this.hub.hopperCount());
        machines.addProperty("hopperCooldownRestarts", to.cooldownRestarts - from.cooldownRestarts);
        machines.addProperty("redstoneClockChanges", to.clockChanges - from.clockChanges);
        json.add("machines", machines);

        JsonObject generation = new JsonObject();
        generation.addProperty("newNetherChunks", to.exploredChunks - from.exploredChunks);
        json.add("generation", generation);
        this.observer.report(mobs, machines, generation);
        json.add("usage", to.usage.since(from.usage));
        return json;
    }

    private void finish() {
        boolean settled = this.holdsNoTurn();
        this.release();
        this.players.checkRunning();

        JsonObject result = new JsonObject();
        result.addProperty("date", Instant.now().toString());
        result.addProperty("platform", this.observer.platform());
        JsonObject environment = ProcessUsage.environment();
        this.observer.describe(environment);
        result.add("environment", environment);
        result.add("workload", this.reportWorkload());
        Objects.requireNonNull(this.measured).entrySet().forEach(entry -> result.add(entry.getKey(), entry.getValue()));
        // A turn that is still held writes its figures meanwhile.
        check(settled, "a stall did not end");
        if (this.stalls != null) {
            result.add("stalls", this.stalls.report());
        }
        result.add("clients", this.players.report());
        List<Explorer> explorers = this.players.explorers();
        if (!explorers.isEmpty()) {
            result.add("explorer", explorers.getFirst().report());
        }
        if (this.settings.measuresEachExplorer()) {
            result.add("explorers", this.reportExplorers());
        }
        Visitor visitor = this.players.visitor();
        if (visitor != null) {
            result.add("visitor", visitor.report());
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

    private JsonArray reportExplorers() {
        JsonArray each = new JsonArray();
        for (int i = 0; i < this.exploration.size(); i++) {
            JsonObject json = this.players.explorers().get(i).report();
            this.exploration.get(i).report(json);
            each.add(json);
        }
        return each;
    }

    private JsonObject reportWorkload() {
        JsonObject json = new JsonObject();
        json.addProperty("hubPlayers", this.settings.hubPlayers());
        json.addProperty("explorers", this.settings.explorers());
        json.addProperty("mobs", this.settings.mobs());
        json.addProperty("hubRadius", this.hub.radius());
        json.addProperty("seed", this.level.getSeed());
        json.addProperty("viewDistance", this.server.getPlayerList().getViewDistance());
        json.addProperty("simulationDistance", this.server.getPlayerList().getSimulationDistance());
        json.addProperty("warmupSeconds", this.settings.warmupSeconds());
        json.addProperty("seconds", this.settings.seconds());
        json.addProperty("stallMillis", this.settings.stallMillis());
        if (this.stalls != null) {
            json.addProperty("stallEveryMillis", this.settings.stallEveryMillis());
        }
        if (this.survival != null) {
            json.addProperty("survival", true);
            json.addProperty("visitors", 1);
        }
        return json;
    }

    /** A run that didn't do the work has no result, however good its times are. Says nothing about how fast it was. */
    private void checkWorked(JsonObject result) {
        this.observer.checkWorked(result);
        check(result.getAsJsonObject("machines").get("redstoneClockChanges").getAsLong() > 0,
                "the redstone stood still");
        check(result.getAsJsonObject("machines").get("hopperCooldownRestarts").getAsLong() > 0,
                "the hoppers of the hub stood still");
        check(result.getAsJsonObject("survival").get("grassBroken").getAsLong() > 0, "nobody broke any grass");
        if (this.settings.measuresEachExplorer()) {
            this.exploration.forEach(ExplorerProgress::checkWorked);
        }
        if (this.survival != null) {
            this.survival.checkWorked(result.getAsJsonObject("activity"));
        }
        Visitor visitor = this.players.visitor();
        if (visitor != null) {
            visitor.checkWorked();
        }
    }
}
