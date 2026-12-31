package com.synsenetwork.vanadium.mixedbench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.FixtureProperties;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.UptimeClock;
import com.synsenetwork.vanadium.live.WindowCounters;
import com.synsenetwork.vanadium.live.WindowTiming;
import jdk.jfr.Recording;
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
     * @param sprint  whether the ticks from the warmup on run as fast as they can, instead of at 20 TPS
     * @param jfrLead ticks of JFR recording before the first window; with a shorter warmup it starts at the end of
     *                setup
     */
    private record Settings(int players, int bases, int warmupTicks, int windowTicks, int windows, boolean sprint,
                            int jfrLead) {
        static Settings ofRun() {
            return new Settings(FixtureProperties.integer("vanadium.mixed.players"),
                    FixtureProperties.integer("vanadium.mixed.bases"),
                    FixtureProperties.integer("vanadium.mixed.warmup"),
                    FixtureProperties.integer("vanadium.mixed.window"),
                    FixtureProperties.integer("vanadium.mixed.windows"),
                    FixtureProperties.flag("vanadium.mixed.sprint"),
                    FixtureProperties.integer("vanadium.mixed.jfrLead"));
        }
    }

    private final MinecraftServer server;
    private final Settings settings = Settings.ofRun();

    /** {@code enabled}, or {@code serial} for a server without Vanadium's waves. */
    private final String mode = Vanadium.config().enabled ? "enabled" : "serial";
    private final UptimeClock clock = UptimeClock.calibrate();
    private final MixedBenchTimeline timeline;
    private final WindowCounters counters;
    private final JsonArray windowResults = new JsonArray();

    /** Built by {@link #start}. */
    private MixedWorld world;

    /** {@code windows.csv}, a line for each window. */
    private final BufferedWriter windowsCsv;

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

    MixedBenchRun(MinecraftServer server) throws IOException {
        this.server = server;
        this.counters = new WindowCounters(server);
        Files.createDirectories(OUTPUT);
        this.windowsCsv = Files.newBufferedWriter(OUTPUT.resolve("windows.csv"));
        this.timeline = new MixedBenchTimeline(server, this.clock, OUTPUT);
    }

    void start() throws IOException {
        this.fixConditions();

        long setupStart = System.nanoTime();
        this.world = new MixedWorld(this.server.overworld(), this.settings.bases(), this.settings.players());
        System.out.println("MIXED_BENCH_SETUP bases=" + this.settings.bases() + " players=" + this.settings.players()
                + " elapsedMs=" + (System.nanoTime() - setupStart) / 1_000_000);

        long now = this.clock.now();
        this.timeline.addBoundary("setup_end", MixedBenchTimeline.NO_WINDOW, now, now);
        System.out.println("MIXED_BENCH_CLOCK uptimeNanos=" + now + " calibrationUncertaintyNanos="
                + this.clock.uncertainty());
        // Too short a warmup for the lead: record readiness too, rather than starting JFR inside a window.
        if (LiveServer.isRecorded() && this.settings.jfrLead() > this.settings.warmupTicks()) {
            this.startRecording(now);
        }
        LiveServer.everyTick(this::endTick);
    }

    private void fixConditions() {
        for (String command : CONDITIONS) {
            LiveServer.runCommand(this.server, command);
        }

        GameRules rules = this.server.getGameRules();
        check(!rules.get(GameRules.ADVANCE_WEATHER) && !rules.get(GameRules.MOB_GRIEFING)
                && !this.server.overworld().isRaining(), "fixed weather and mob griefing rules were not applied");
    }

    private void endTick() throws IOException {
        if (this.phase == Phase.DONE) {
            return;
        }

        // Completion first, before this hook's own work (which belongs to the gap before the next completion).
        long end = this.clock.now();
        this.timeline.ticks().add(this.server, end);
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
        if (LiveServer.isRecorded() && this.recording == null
                && this.phaseTicks >= this.settings.warmupTicks() - this.settings.jfrLead()) {
            this.startRecording(end);
        }
    }

    private void startRecording(long end) throws IOException {
        long mark = this.clock.now();
        this.recording = LiveServer.record();
        this.timeline.addBoundary("jfr_start", MixedBenchTimeline.NO_WINDOW, end, mark);
    }

    private void beginMeasuring(long end) throws IOException {
        long mark = this.clock.now();
        this.flushTicks();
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
        if (this.window == 0) {
            FixtureOutput.line(this.windowsCsv, "mode,window," + String.join(",", row.keySet()));
        }
        FixtureOutput.line(this.windowsCsv,
                this.mode + "," + this.window + "," + FixtureOutput.csv(row.values()));
        this.windowsCsv.flush();
        JsonObject result = FixtureOutput.json(row);
        result.addProperty("window", this.window);
        this.windowResults.add(result);
        System.out.println(
                "MIXED_BENCH_WINDOW mode=" + this.mode + " window=" + this.window + " " + FixtureOutput.log(row));
    }

    private void finish() throws IOException {
        this.next(Phase.DONE);
        if (this.settings.sprint()) {
            this.server.tickRateManager().stopSprinting();
        }
        if (this.recording != null) {
            this.recording.stop();
        }
        this.windowsCsv.close();
        this.timeline.close();
        this.counters.writeThreads(OUTPUT.resolve("threads.csv"));
        this.writeEntities();
        LiveServer.publish(this.server, "mixed-bench", this.result());
        this.world.close();
        System.out.println("MIXED_BENCH_PASSED mode=" + this.mode + " windows=" + this.settings.windows());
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
        result.addProperty("mode", this.mode);
        result.addProperty("players", this.settings.players());
        result.addProperty("bases", this.settings.bases());
        result.addProperty("warmupTicks", this.settings.warmupTicks());
        result.addProperty("windowTicks", this.settings.windowTicks());
        result.addProperty("windows", this.settings.windows());
        result.addProperty("sprint", this.settings.sprint());
        result.addProperty("jfrLeadTicks", this.settings.jfrLead());
        result.addProperty("uptimeCalibrationUncertaintyNanos", this.clock.uncertainty());
        result.add("windowResults", this.windowResults);
        return result;
    }
}
