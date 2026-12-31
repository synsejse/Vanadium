package com.synsenetwork.vanadium.mixedbench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.diagnostics.PerformanceResults;
import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.FixtureProperties;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.UptimeClock;
import com.synsenetwork.vanadium.live.WindowCounters;
import com.synsenetwork.vanadium.live.WindowTiming;
import jdk.jfr.Recording;
import jdk.jfr.RecordingState;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.synsenetwork.vanadium.live.Checks.check;

/** A run of {@link MixedBench}: it sets up the world, waits until that has settled, warms up and measures. */
final class MixedBenchRun {
    /** Five minutes at 20 TPS for chunk generation around every player to finish. */
    private static final int READY_LIMIT = 6000;
    private static final int STABLE_TICKS = 100;
    private static final Path OUTPUT = Path.of("mixed-bench");
    private static final String START_AT_DUSK = "time set 12000";

    /** Repeatable conditions: no weather changes, no block damage from mobs, the same dusk start. */
    private static final List<String> CONDITIONS = List.of("gamerule advance_weather false", "weather clear",
            "gamerule mob_griefing false", START_AT_DUSK);

    /** What the ticks are for. */
    private enum Phase {
        READY, WARMUP, MEASURE, DONE;

        /** The phase's name in the files and the log. */
        private final String label = this.name().toLowerCase(Locale.ROOT);
    }

    /**
     * The build's {@code mixed.*} properties.
     *
     * @param mode             {@code enabled}, or {@code serial} for a server without Vanadium's waves
     * @param sprint           whether the ticks from the warmup on run as fast as they can, instead of at 20 TPS
     * @param parallelSpawning what the server's configuration must say
     * @param jfrLead          ticks of JFR recording before the first window; with a shorter warmup it starts at the
     *                         end of setup
     * @param jfr              whether the run is recorded
     */
    private record Settings(String mode, int players, int bases, int warmupTicks, int windowTicks, int windows,
                            boolean sprint, boolean parallelSpawning, int jfrLead, boolean jfr) {
        static Settings ofRun() {
            return new Settings(FixtureProperties.text("vanadium.mixed.mode"),
                    FixtureProperties.integer("vanadium.mixed.players"),
                    FixtureProperties.integer("vanadium.mixed.bases"),
                    FixtureProperties.integer("vanadium.mixed.warmup"),
                    FixtureProperties.integer("vanadium.mixed.window"),
                    FixtureProperties.integer("vanadium.mixed.windows"),
                    FixtureProperties.flag("vanadium.mixed.sprint"),
                    FixtureProperties.flag("vanadium.mixed.parallelSpawning"),
                    FixtureProperties.integer("vanadium.mixed.jfrLead"), Boolean.getBoolean("vanadium.live.jfr"));
        }
    }

    /** One thing to keep of a run that ends early. */
    @FunctionalInterface
    private interface Step {
        void run() throws IOException;
    }

    private final MinecraftServer server;
    private final Settings settings = Settings.ofRun();
    private final UptimeClock clock = UptimeClock.calibrate();
    private final MixedBenchTimeline timeline;
    private final WindowCounters counters;
    private final JsonArray windowResults = new JsonArray();

    /** Built by {@link #start}. */
    private MixedWorld world;

    /** {@code windows.csv}, a line for each window. Nothing is written until the world is set up. */
    private Writer windowsCsv = Writer.nullWriter();

    /** Null while nothing is recorded. */
    private @Nullable Recording recording;

    private Phase phase = Phase.READY;
    private int phaseTicks;

    /** For how many ticks the number of loaded chunks has stayed the same. */
    private int stableTicks;
    private int loadedChunks = -1;
    private int window;

    /** Completion of the tick before the current window (its {@code t0}). */
    private long windowStart;

    /** The world's health when the current window began. */
    private MixedWorld.Health health = new MixedWorld.Health(0, 0, 0);

    /** The ID of the last tick before the recording, or -1 without one. */
    private int recordingTick = -1;

    /** The ID of the last tick before the first window, and the time of day then. */
    private int measureTick;
    private long measureDayTime;

    /** Whether there is nothing left to keep: the result is published, or the run has been aborted. */
    private boolean isOver;

    MixedBenchRun(MinecraftServer server) {
        this.server = server;
        this.timeline = new MixedBenchTimeline(server, this.clock);
        this.counters = new WindowCounters(server);
    }

    void start() throws IOException {
        String mode = this.settings.mode();
        check(List.of("enabled", "serial").contains(mode), "unknown mixed.mode " + mode);
        int jfrLead = this.settings.jfrLead();
        check(jfrLead > 0, "mixed.jfrLead must be positive, not " + jfrLead);
        ServerLifecycleEvents.SERVER_STOPPING.register(current -> {
            if (current == this.server) {
                this.abort();
            }
        });
        this.checkConfig();
        this.fixConditions();

        long setupStart = System.nanoTime();
        this.world = new MixedWorld(this.server.overworld(), this.settings.bases(), this.settings.players());
        System.out.println("MIXED_BENCH_SETUP bases=" + this.settings.bases() + " players=" + this.settings.players()
                + " spawnArm=" + spawnArm() + " elapsedMs=" + (System.nanoTime() - setupStart) / 1_000_000);
        Files.createDirectories(OUTPUT);
        this.windowsCsv = Files.newBufferedWriter(OUTPUT.resolve("windows.csv"));
        this.timeline.open(OUTPUT);

        long now = this.clock.now();
        this.timeline.addBoundary("setup_end", MixedBenchTimeline.NO_WINDOW, now, now);
        System.out.println("MIXED_BENCH_CLOCK uptimeNanos=" + now + " calibrationUncertaintyNanos="
                + this.clock.uncertainty());
        // Too short a warmup for the lead: record readiness too, rather than starting JFR inside a window.
        if (this.settings.jfr() && jfrLead > this.settings.warmupTicks()) {
            this.startRecording(now);
        }
        ServerTickEvents.END_SERVER_TICK.register(current -> {
            if (current != this.server || this.phase == Phase.DONE) {
                return;
            }

            try {
                this.endTick();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private void checkConfig() {
        String mode = this.settings.mode();
        boolean enabled = Vanadium.config().enabled;
        check(enabled == mode.equals("enabled"),
                "mixed.mode=" + mode + " but vanadium.toml has enabled=" + enabled);
        boolean parallelSpawning = Vanadium.config().parallelSpawning;
        check(parallelSpawning == this.settings.parallelSpawning(),
                "mixed.parallelSpawning=" + this.settings.parallelSpawning()
                        + " but vanadium.toml has parallelSpawning=" + parallelSpawning);
    }

    private void fixConditions() {
        for (String command : CONDITIONS) {
            LiveServer.runCommand(this.server, command);
        }

        GameRules rules = this.server.getGameRules();
        check(!rules.get(GameRules.ADVANCE_WEATHER) && !rules.get(GameRules.MOB_GRIEFING)
                && !this.server.overworld().isRaining(), "fixed weather and mob griefing rules were not applied");
    }

    /**
     * The resolved spawning arm: {@code off} (Vanadium disabled), {@code serial-spawning}
     * ({@code parallelSpawning = false}), or {@code participants-<auto|N>} ({@code -Dvanadium.spawnParticipants}). See
     * docs/src/content/docs/profiling.mdx.
     */
    private static String spawnArm() {
        if (!Vanadium.config().enabled) {
            return "off";
        }
        if (!Vanadium.config().parallelSpawning) {
            return "serial-spawning";
        }
        return "participants-" + LiveServer.vanadium().scheduler().spawnParticipantsLabel();
    }

    private void endTick() throws IOException {
        // Completion first, before this hook's own work (which belongs to the gap before the next completion).
        long end = this.clock.now();
        this.timeline.addTick(this.phase.label, this.currentWindow(), end);
        this.phaseTicks++;
        if (this.phase != Phase.READY) {
            this.world.walk();
        }
        this.world.sample();
        switch (this.phase) {
            case READY -> this.awaitReady(end);
            case WARMUP -> this.warmUp(end);
            case MEASURE -> {
                if (this.phaseTicks >= this.settings.windowTicks()) {
                    this.endWindow(end);
                }
            }
        }
    }

    private int currentWindow() {
        return this.phase == Phase.MEASURE ? this.window : MixedBenchTimeline.NO_WINDOW;
    }

    private void next(Phase phase) {
        this.phase = phase;
        this.phaseTicks = 0;
    }

    private void flushTicks() throws IOException {
        this.timeline.flushTicks(this.phase.label, this.currentWindow());
    }

    /** Players loaded and entity-ticking, and the loaded-chunk count unchanged for five seconds. */
    private void awaitReady(long end) throws IOException {
        // The abort keeps the readiness ticks.
        check(this.phaseTicks <= READY_LIMIT,
                "chunks around the players did not settle within " + READY_LIMIT + " ticks");
        int chunks = 0;
        for (ServerLevel level : this.server.getAllLevels()) {
            chunks += level.getChunkSource().getLoadedChunksCount();
        }
        this.stableTicks = chunks == this.loadedChunks ? this.stableTicks + 1 : 0;
        this.loadedChunks = chunks;
        if (this.stableTicks < STABLE_TICKS || !this.world.isReady()) {
            return;
        }

        System.out.println("MIXED_BENCH_READY ticks=" + this.phaseTicks + " loadedChunks=" + chunks);
        long mark = this.clock.now();
        this.flushTicks();
        LiveServer.runCommand(this.server, START_AT_DUSK);
        int warmupTicks = this.settings.warmupTicks();
        if (this.settings.sprint()) {
            this.server.tickRateManager().requestGameToSprint(
                    warmupTicks + this.settings.windowTicks() * this.settings.windows() + 1);
        }
        this.timeline.addBoundary("ready_end", MixedBenchTimeline.NO_WINDOW, end, mark);
        this.next(Phase.WARMUP);
        this.startRecordingIfDue(end);
        // No warmup: this readiness tick is also the first window's boundary.
        if (warmupTicks == 0) {
            this.beginMeasuring(end);
        }
    }

    private void warmUp(long end) throws IOException {
        this.startRecordingIfDue(end);
        if (this.phaseTicks >= this.settings.warmupTicks()) {
            this.beginMeasuring(end);
        }
    }

    private void startRecordingIfDue(long end) throws IOException {
        if (this.settings.jfr() && this.recording == null
                && this.phaseTicks >= this.settings.warmupTicks() - this.settings.jfrLead()) {
            this.startRecording(end);
        }
    }

    private void startRecording(long end) throws IOException {
        long mark = this.clock.now();
        Recording recording = LiveServer.recording();
        // Also written by the JDK's own exit hook if the JVM exits (System.exit, SIGTERM) before it is stopped.
        recording.setDestination(Path.of("live.jfr"));
        recording.setDumpOnExit(true);
        recording.start();
        this.recording = recording;
        this.recordingTick = this.server.getTickCount();
        this.timeline.addBoundary("jfr_start", MixedBenchTimeline.NO_WINDOW, end, mark);
    }

    private void beginMeasuring(long end) throws IOException {
        long mark = this.clock.now();
        this.flushTicks();
        this.measureDayTime = this.server.overworld().getOverworldClockTime();
        this.measureTick = this.server.getTickCount();
        this.health = this.world.health();
        this.next(Phase.MEASURE);
        this.windowStart = end;
        this.timeline.addBoundary("measure_start", 0, end, mark);
        this.counters.begin();
    }

    private void endWindow(long end) throws IOException {
        long mark = this.clock.now();
        MixedWorld.Health health = this.world.health();
        Map<String, @Nullable Number> extra = new LinkedHashMap<>(this.counters.world());
        extra.put("redstone_toggles", health.redstoneToggles() - this.health.redstoneToggles());
        extra.put("smelted_total", this.world.smelted());
        extra.put("player_corrections", health.corrections() - this.health.corrections());
        extra.put("walker_stalls", health.stalls() - this.health.stalls());
        extra.put("players_online", this.server.getPlayerCount());
        extra.putAll(WindowTiming.columns(this.windowStart, this.timeline.ticks()));
        Map<String, @Nullable Number> row = this.counters.end(this.timeline.ticks(), extra);
        this.flushTicks();
        this.health = health;

        this.writeWindow(row);
        this.timeline.addBoundary("window_end", this.window, end, mark);
        this.window++;
        this.windowStart = end;
        if (this.window == this.settings.windows()) {
            this.finish();
            return;
        }

        this.next(Phase.MEASURE);
        this.counters.begin();
    }

    private void writeWindow(Map<String, @Nullable Number> row) throws IOException {
        String mode = this.settings.mode();
        if (this.window == 0) {
            FixtureOutput.line(this.windowsCsv, "mode,window," + String.join(",", row.keySet()));
        }
        FixtureOutput.line(this.windowsCsv, mode + "," + this.window + "," + FixtureOutput.csv(row.values()));
        this.windowsCsv.flush();
        JsonObject result = FixtureOutput.json(row);
        result.addProperty("window", this.window);
        this.windowResults.add(result);
        System.out.println(
                "MIXED_BENCH_WINDOW mode=" + mode + " window=" + this.window + " " + FixtureOutput.log(row));
    }

    private void finish() throws IOException {
        this.next(Phase.DONE);
        if (this.settings.sprint()) {
            this.server.tickRateManager().stopSprinting();
        }
        this.stopRecording();
        this.windowsCsv.close();
        this.timeline.closeTicks();
        this.timeline.closeBoundaries();
        this.counters.writeThreads(OUTPUT.resolve("threads.csv"));
        this.writeEntities();
        check(PerformanceResults.publish(this.server, LiveServer.vanadium().scheduler(), "mixed-bench",
                this.result()) != null, "the mixed-bench result could not be saved");
        this.isOver = true;
        this.world.close();
        System.out.println("MIXED_BENCH_PASSED mode=" + this.settings.mode() + " windows=" + this.settings.windows());
        LiveServer.finish(this.server, "mixedBench");
    }

    /** What the world contained at the end: entity types, and item entities by item. */
    private void writeEntities() throws IOException {
        Map<String, Integer> census = new HashMap<>();
        for (ServerLevel level : this.server.getAllLevels()) {
            for (Entity entity : level.getAllEntities()) {
                census.merge(EntityType.getKey(entity.getType()).toString(), 1, Integer::sum);
                if (entity instanceof ItemEntity item) {
                    census.merge("item/" + BuiltInRegistries.ITEM.getKey(item.getItem().getItem()), 1, Integer::sum);
                }
            }
        }

        List<Map.Entry<String, Integer>> most = new ArrayList<>(census.entrySet());
        most.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        try (BufferedWriter out = Files.newBufferedWriter(OUTPUT.resolve("entities.csv"))) {
            FixtureOutput.line(out, "type,count");
            for (Map.Entry<String, Integer> type : most) {
                FixtureOutput.line(out, type.getKey() + "," + type.getValue());
            }
        }
    }

    private JsonObject result() {
        JsonObject result = new JsonObject();
        result.addProperty("mode", this.settings.mode());
        result.addProperty("spawnArm", spawnArm());
        result.addProperty("parallelSpawning", Vanadium.config().parallelSpawning);
        result.addProperty("spawnParticipants", LiveServer.vanadium().scheduler().spawnParticipantsLabel());
        result.addProperty("players", this.settings.players());
        result.addProperty("bases", this.settings.bases());
        result.addProperty("warmupTicks", this.settings.warmupTicks());
        result.addProperty("windowTicks", this.settings.windowTicks());
        result.addProperty("windows", this.settings.windows());
        result.addProperty("sprint", this.settings.sprint());
        result.addProperty("jfr", this.settings.jfr());
        result.addProperty("jfrLeadTicks", this.settings.jfrLead());
        // The recording's actual lead: ticks completed after it started and before the first window.
        result.addProperty("jfrRecordedLeadTicks",
                this.recordingTick < 0 ? null : this.measureTick - this.recordingTick);
        result.addProperty("uptimeCalibrationUncertaintyNanos", this.clock.uncertainty());

        JsonArray rollingTicks = new JsonArray();
        for (int ticks : WindowTiming.ROLLING_TICKS) {
            rollingTicks.add(ticks);
        }
        result.add("rollingTpsTicks", rollingTicks);

        JsonArray collectors = new JsonArray();
        for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            collectors.add(collector.getName());
        }
        result.add("garbageCollectors", collectors);

        result.addProperty("dayTimeAtFirstWindow", this.measureDayTime);
        result.addProperty("viewDistance", this.server.getPlayerList().getViewDistance());
        result.addProperty("simulationDistance", this.server.getPlayerList().getSimulationDistance());
        result.addProperty("jvmArgs", String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        result.add("windowResults", this.windowResults);
        return result;
    }

    /**
     * Stopping writes the recording to its {@code live.jfr} destination. At most once, whichever path gets here first.
     */
    private void stopRecording() {
        Recording recording = this.recording;
        if (recording == null) {
            return;
        }

        this.recording = null;
        if (recording.getState() == RecordingState.RUNNING) {
            recording.stop();
        }
        if (recording.getState() != RecordingState.CLOSED) {
            recording.close();
        }
    }

    /**
     * The server is stopping before {@link #finish} completed: on a crash (this fixture's or anything else's, after
     * vanilla wrote the crash report) or a shutdown request such as SIGTERM. Keeps the buffered ticks since the last
     * boundary and the JFR recording, closes the files and does not publish or mark a pass. Best effort and at most
     * once: each step's failure is logged and never thrown, so the original error stays the one reported.
     *
     * <p>Not reached when the server thread never returns (a stall the watchdog ends with {@code System.exit}, after
     * its crash report) or the JVM is halted or killed: the pending ticks are then lost, and the recording survives
     * only where the JDK's exit hook gets to write it ({@code System.exit} and SIGTERM, not {@code halt} or SIGKILL).
     */
    private void abort() {
        if (this.isOver) {
            return;
        }

        this.isOver = true;
        System.out.println("MIXED_BENCH_ABORTED mode=" + this.settings.mode() + " phase=" + this.phase.label
                + " window=" + this.window + " pendingTicks=" + this.timeline.ticks().size());
        attempt("pending ticks", this::flushTicks);
        attempt("JFR recording", this::stopRecording);
        attempt("windows.csv", this.windowsCsv::close);
        attempt("ticks.csv", this.timeline::closeTicks);
        attempt("boundaries.csv", this.timeline::closeBoundaries);
        this.next(Phase.DONE);
    }

    private static void attempt(String what, Step step) {
        try {
            step.run();
        } catch (Throwable e) {
            Vanadium.LOGGER.warn("Mixed benchmark could not keep its {} while stopping", what, e);
        }
    }
}
