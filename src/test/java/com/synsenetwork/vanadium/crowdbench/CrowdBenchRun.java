package com.synsenetwork.vanadium.crowdbench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.diagnostics.PerformanceResults;
import com.synsenetwork.vanadium.live.BotTraffic;
import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.FixtureProperties;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TickLog;
import com.synsenetwork.vanadium.live.UptimeClock;
import com.synsenetwork.vanadium.live.WindowCounters;
import com.synsenetwork.vanadium.live.WindowTiming;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.StackTrace;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/** A run of {@link CrowdBench}: everyone joins, the crowd warms up, then come the windows and the stutters. */
final class CrowdBenchRun {
    /** From a change of options to the next window. */
    static final int SETTLING_TICKS = 20;
    private static final int JOIN_LIMIT = 2400;

    /** A recording begins so many ticks before the first window. */
    private static final int JFR_LEAD = 100;
    private static final Path OUTPUT = Path.of("crowd-bench");

    /**
     * Same conditions every run: a clear night without block damage, sleeping or patrols, and portals that take
     * players at once.
     */
    private static final List<String> CONDITIONS = List.of("gamerule advance_weather false",
            "gamerule advance_time false", "gamerule mob_griefing false", "gamerule spawn_patrols false",
            "gamerule spawn_wandering_traders false", "gamerule players_nether_portal_default_delay 0",
            "weather clear", "time set 18000");

    /** What the ticks are for. */
    private enum Phase { JOIN, WARMUP, SETTLE, MEASURE, PREPARE, STUTTER, DONE }

    /**
     * The build's {@code crowd.*} properties.
     *
     * @param radius   half the side of the fenced square, in blocks
     * @param stutters the causes to try after the windows, or none
     * @param compared the options that every other window changes, or none
     * @param jfr      whether the run is recorded
     */
    record Settings(int players, int mobs, int items, int radius, int warmupTicks, int windowTicks, int windows,
                    int clientThreads, String stutters, String compared, boolean jfr) {
        static Settings ofRun() {
            return new Settings(FixtureProperties.integer("vanadium.crowd.players"),
                    FixtureProperties.integer("vanadium.crowd.mobs"),
                    FixtureProperties.integer("vanadium.crowd.items"),
                    FixtureProperties.integer("vanadium.crowd.radius"),
                    FixtureProperties.integer("vanadium.crowd.warmup"),
                    FixtureProperties.integer("vanadium.crowd.window"),
                    FixtureProperties.integer("vanadium.crowd.windows"),
                    FixtureProperties.integer("vanadium.crowd.clientThreads"),
                    FixtureProperties.text("vanadium.crowd.stutters"),
                    FixtureProperties.text("vanadium.crowd.compare"), Boolean.getBoolean("vanadium.live.jfr"));
        }
    }

    /** From a cause to the end of what it did to the server. */
    @Name("crowd.Stutter")
    @Label("Crowd Stutter")
    @Category("Vanadium")
    @StackTrace(false)
    private static final class StutterEvent extends Event {
        @Label("Cause")
        private final String cause;

        StutterEvent(String cause) {
            this.cause = cause;
        }
    }

    /** A cause that has happened, while the server is watched. */
    private static final class Stutter {
        private final Stutters.Cause cause;

        /** When the tick ended after which the cause ran, on the tick log's clock. */
        private final long tickEnd;
        private final StutterEvent event;

        /** By {@code nanoTime}. */
        private long start;

        /** The cause's own work. */
        private long causeNanos;

        /** From the start until what the cause asked for had happened; 0 before that. */
        private long doneNanos;

        Stutter(Stutters.Cause cause, long tickEnd) {
            this.cause = cause;
            this.tickEnd = tickEnd;
            this.event = new StutterEvent(cause.name());
        }

        void begin() {
            this.event.begin();
            this.start = System.nanoTime();
            this.cause.action().run();
            this.causeNanos = System.nanoTime() - this.start;
        }

        void watch() {
            if (this.doneNanos == 0 && this.cause.done().getAsBoolean()) {
                this.doneNanos = System.nanoTime() - this.start;
            }
        }
    }

    private final MinecraftServer server;
    private final Settings settings = Settings.ofRun();
    private final BotTraffic traffic = new BotTraffic();
    private final Crowd crowd;
    private final List<Stutters.Cause> causes;

    /** Null unless {@code crowd.compare} names options. */
    private final @Nullable Comparison comparison;
    private final UptimeClock clock = UptimeClock.calibrate();
    private final WindowCounters counters;
    private final TickLog ticks = new TickLog();

    /** {@code windows.csv}, a line for each window. */
    private final BufferedWriter csv;
    private final JsonArray windowResults = new JsonArray();
    private final JsonArray stutterResults = new JsonArray();
    private @Nullable Recording recording;

    private Phase phase = Phase.JOIN;
    private int phaseTicks;
    private int window;

    /** When the last tick before the window ended, on the tick log's clock. */
    private long windowStart;

    /** The index of the cause that comes next or is being watched. */
    private int nextCause;

    /** The latest, or null before the first. */
    private @Nullable Stutter stutter;

    CrowdBenchRun(MinecraftServer server) throws IOException {
        this.server = server;
        this.crowd = new Crowd(server, this.settings, this.traffic);
        this.causes = new Stutters(this.crowd).select(this.settings.stutters());
        this.comparison = this.settings.compared().isEmpty() ? null : new Comparison(server, this.settings.compared());
        this.counters = new WindowCounters(server);
        this.csv = Files.newBufferedWriter(Files.createDirectories(OUTPUT).resolve("windows.csv"));
    }

    void start() {
        for (String command : CONDITIONS) {
            LiveServer.runCommand(this.server, command);
        }
        this.crowd.build();

        int players = this.settings.players();
        int leaving = this.causes.stream().mapToInt(Stutters.Cause::leaving).sum();
        check(leaving <= players,
                "crowd.stutters takes " + leaving + " players out of the crowd, which has " + players);
        this.crowd.addBots(players + (this.causes.isEmpty() ? 0 : Stutters.JOINING));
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
        System.out.println("CROWD_BENCH_SETUP players=" + players + " mobs=" + this.settings.mobs() + " items="
                + this.settings.items() + " radius=" + this.settings.radius());
    }

    private void endTick() throws IOException {
        long end = this.clock.now();
        if (this.phase == Phase.MEASURE || this.phase == Phase.STUTTER) {
            int tick = this.server.getTickCount();
            this.ticks.add(tick, this.server.getTickTimesNanos()[tick % 100], end);
        }
        this.phaseTicks++;
        this.crowd.keepUp();
        switch (this.phase) {
            case JOIN -> this.join();
            case WARMUP -> this.warmUp(end);
            case SETTLE -> this.settle(end);
            case MEASURE -> this.measure(end);
            case PREPARE -> this.prepareStutter(end);
            case STUTTER -> this.watchStutter();
        }
    }

    private void next(Phase phase) {
        this.phase = phase;
        this.phaseTicks = 0;
    }

    private void join() {
        int players = this.settings.players();
        check(this.phaseTicks < JOIN_LIMIT, () -> "only " + this.server.getPlayerCount() + " of " + players
                + " bots joined within " + JOIN_LIMIT + " ticks");
        // One login per tick, like a busy server's restart.
        if (this.phaseTicks <= players) {
            this.crowd.connect(this.phaseTicks - 1);
        }
        this.crowd.placeArrivals();
        if (this.crowd.isComplete()) {
            System.out.println("CROWD_BENCH_READY ticks=" + this.phaseTicks);
            this.next(Phase.WARMUP);
        }
    }

    private void warmUp(long end) {
        int warmupTicks = this.settings.warmupTicks();
        if (this.settings.jfr() && this.phaseTicks == Math.max(1, warmupTicks - JFR_LEAD)) {
            this.recording = LiveServer.recording();
            this.recording.start();
        }
        if (this.comparison != null) {
            this.comparison.setChanged(this.phaseTicks / SETTLING_TICKS % 2 == 1);
        }
        if (this.phaseTicks >= warmupTicks) {
            this.traffic.take();
            this.nextWindow(end);
        }
    }

    private void nextWindow(long end) {
        if (this.comparison == null) {
            this.beginWindow(end);
            return;
        }

        this.comparison.setChanged(this.comparison.isChanged(this.window));
        this.next(Phase.SETTLE);
    }

    private void settle(long end) {
        if (this.phaseTicks >= SETTLING_TICKS) {
            this.traffic.take();
            this.beginWindow(end);
        }
    }

    private void beginWindow(long end) {
        this.next(Phase.MEASURE);
        this.windowStart = end;
        this.traffic.census().resume();
        this.counters.begin();
    }

    private void measure(long end) throws IOException {
        if (this.phaseTicks < this.settings.windowTicks()) {
            return;
        }

        this.endWindow();
        this.window++;
        this.ticks.clear();
        if (this.window < this.settings.windows()) {
            this.nextWindow(end);
            return;
        }

        if (this.comparison != null) {
            this.comparison.setChanged(false);
        }
        this.nextStutter();
    }

    private void endWindow() throws IOException {
        this.traffic.census().pause();
        Map<String, @Nullable Number> extra = new LinkedHashMap<>(this.counters.world());
        extra.putAll(this.traffic.take());
        extra.put("players_online", this.server.getPlayerCount());
        extra.putAll(WindowTiming.columns(this.windowStart, this.ticks));
        Map<String, @Nullable Number> row = this.counters.end(this.ticks, extra);

        if (this.window == 0) {
            FixtureOutput.line(this.csv, "window," + String.join(",", row.keySet()));
        }
        FixtureOutput.line(this.csv, this.window + "," + FixtureOutput.csv(row.values()));
        JsonObject result = FixtureOutput.json(row);
        result.addProperty("window", this.window);
        if (this.comparison != null) {
            result.addProperty("changed", this.comparison.isChanged(this.window));
            this.comparison.add(this.window, row);
        }
        this.windowResults.add(result);
        System.out.println("CROWD_BENCH_WINDOW window=" + this.window + " " + FixtureOutput.log(row));
    }

    private void nextStutter() throws IOException {
        if (this.nextCause == this.causes.size()) {
            this.finish();
            return;
        }

        this.next(Phase.PREPARE);
    }

    private void prepareStutter(long end) {
        Stutters.Cause cause = this.causes.get(this.nextCause);
        check(this.phaseTicks < Stutters.LIMIT, () -> cause.name() + " has nowhere to happen");
        if (!cause.ready().getAsBoolean()) {
            return;
        }

        this.next(Phase.STUTTER);
        this.traffic.take();
        this.traffic.travellers().take();
        this.stutter = new Stutter(cause, end);
        this.stutter.begin();
    }

    private void watchStutter() throws IOException {
        Stutter stutter = Objects.requireNonNull(this.stutter);
        stutter.watch();
        boolean isOver = stutter.doneNanos != 0 && this.phaseTicks >= Stutters.TICKS;
        if (!isOver && this.phaseTicks < Stutters.LIMIT) {
            return;
        }

        this.endStutter(stutter);
        this.ticks.clear();
        this.nextCause++;
        this.nextStutter();
    }

    /**
     * {@code cause_ms} is the cause's own work on the server thread, between two ticks; the ticks do not contain it.
     * {@code done_ms} is how long it took until what it asked for had happened, 0 if it did not. The delays are the
     * crowd's; those of the players who went to new terrain stand apart. {@code cycle_*} is the time from the end of
     * one tick to the end of the next, beginning with the cause, so it also tells what kept the server from starting a
     * tick on time.
     */
    private void endStutter(Stutter stutter) {
        stutter.event.commit();
        long[] cycles = new long[this.ticks.size()];
        long previousEnd = stutter.tickEnd;
        for (int i = 0; i < cycles.length; i++) {
            cycles[i] = this.ticks.endNanos(i) - previousEnd;
            previousEnd = this.ticks.endNanos(i);
        }
        Arrays.sort(cycles);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cause", stutter.cause.name());
        row.put("cause_ms", stutter.causeNanos / 1e6);
        row.put("done_ms", stutter.doneNanos / 1e6);
        addDurations(row, "tick", this.ticks.sortedDurations());
        addDurations(row, "cycle", cycles);
        Map<String, Number> crowd = this.traffic.take();
        for (String column : List.of("update_gap_p99_ms", "update_gap_max_ms", "block_ack_p99_ms",
                "block_ack_max_ms")) {
            row.put(column, crowd.get(column));
        }
        Map<String, Number> travellers = this.traffic.travellers().take();
        for (String column : List.of("update_gap_max_ms", "block_ack_max_ms")) {
            row.put("travellers_" + column, travellers.get(column));
        }
        System.out.println("CROWD_BENCH_STUTTER " + FixtureOutput.log(row));
        this.stutterResults.add(FixtureOutput.json(row));
    }

    private static void addDurations(Map<String, Object> row, String name, long[] sorted) {
        row.put(name + "_max_ms", sorted[sorted.length - 1] / 1e6);
        row.put(name + "_p95_ms", sorted[sorted.length * 95 / 100] / 1e6);
        row.put(name + "_mean_ms", (double) Arrays.stream(sorted).sum() / sorted.length / 1e6);
    }

    private void finish() throws IOException {
        this.next(Phase.DONE);
        if (this.recording != null) {
            this.recording.stop();
            this.recording.dump(Path.of("live.jfr"));
            this.recording.close();
        }
        this.csv.close();
        try (BufferedWriter out = Files.newBufferedWriter(OUTPUT.resolve("packets.csv"))) {
            FixtureOutput.line(out, "type,packets,bytes");
            for (String line : this.traffic.census().lines()) {
                FixtureOutput.line(out, line);
            }
        }
        this.counters.writeThreads(OUTPUT.resolve("threads.csv"));
        check(PerformanceResults.publish(this.server, LiveServer.vanadium().scheduler(), "crowd-bench",
                this.result()) != null, "the crowd-bench result could not be saved");
        System.out.println("CROWD_BENCH_PASSED windows=" + this.settings.windows());
        LiveServer.finish(this.server, "crowdBench");
    }

    private JsonObject result() {
        JsonObject result = new JsonObject();
        result.addProperty("enabled", Vanadium.config().enabled);
        result.addProperty("players", this.settings.players());
        result.addProperty("mobs", this.settings.mobs());
        result.addProperty("items", this.settings.items());
        result.addProperty("radius", this.settings.radius());
        result.addProperty("warmupTicks", this.settings.warmupTicks());
        result.addProperty("windowTicks", this.settings.windowTicks());
        result.addProperty("clientThreads", this.settings.clientThreads());
        result.addProperty("jfr", this.settings.jfr());
        result.addProperty("viewDistance", this.server.getPlayerList().getViewDistance());
        result.addProperty("simulationDistance", this.server.getPlayerList().getSimulationDistance());
        result.addProperty("compressionThreshold", this.server.getCompressionThreshold());
        result.addProperty("jvmArgs", String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        result.add("windowResults", this.windowResults);
        if (this.comparison != null) {
            result.add("comparison", this.comparison.report());
        }
        if (!this.causes.isEmpty()) {
            result.add("stutters", this.stutterResults);
        }
        return result;
    }
}
