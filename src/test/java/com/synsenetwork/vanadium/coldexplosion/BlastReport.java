package com.synsenetwork.vanadium.coldexplosion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.diagnostics.PerformanceResults;
import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.UptimeClock;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.monster.Creeper;
import org.jspecify.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.synsenetwork.vanadium.live.Checks.check;

/** What came of a run: that its explosions were the ones its arm promises, and a row about each. */
final class BlastReport {
    /** The baseline of a blast is the median of so many ticks before the creeper primes. */
    static final int BASELINE_TICKS = 20;

    /** So many ticks after a blast are in its row. */
    static final int NEXT_TICKS = 5;

    private final ColdExplosionRun.Settings settings;
    private final Arenas arenas;
    private final TickSeries ticks;
    private final UptimeClock clock;
    private final List<ExplosionLog.Explosion> explosions = ExplosionLog.explosions();

    /** Null unless the JVM logged them. */
    private final @Nullable ClassLoads loads;

    /** By column, a row for each blast. */
    private final List<Map<String, @Nullable Object>> rows = new ArrayList<>();

    /** The lines of {@code blast-classes.csv}. */
    private final List<String> classes = new ArrayList<>();

    BlastReport(ColdExplosionRun.Settings settings, Arenas arenas, TickSeries ticks, UptimeClock clock)
            throws IOException {
        this.settings = settings;
        this.arenas = arenas;
        this.ticks = ticks;
        this.clock = clock;
        this.checkSources();
        this.loads = settings.classLog() ? ClassLoads.parse(Files.readAllLines(Path.of("class-load.log"))) : null;
        for (int i = settings.warmsUp() ? 0 : 1; i <= settings.blasts(); i++) {
            this.addRow(arenas.get(i));
        }
        this.checkOrder();
        this.checkRoutes();
    }

    private void checkSources() {
        for (ExplosionLog.Explosion explosion : this.explosions) {
            check(this.arenas.hasCreeper(explosion.source()), "incidental explosion: " + explosion);
        }
    }

    private void addRow(Arena arena) {
        List<ExplosionLog.Explosion> own = this.explosions.stream()
                .filter(explosion -> explosion.source() == arena.creeper()).toList();
        check(own.size() == 1, "arena " + arena.index() + "'s creeper exploded " + own.size() + " times");
        ExplosionLog.Explosion blast = own.getFirst();
        int ignited = arena.igniteTick();
        int fuse = blast.tick() - ignited;
        check(fuse >= Arena.FUSE && fuse <= Arena.FUSE + 2,
                "arena " + arena.index() + " exploded " + fuse + " ticks after ignition");

        long baseline = this.ticks.median(ignited - BASELINE_TICKS + 1, ignited);
        Map<String, @Nullable Object> row = new LinkedHashMap<>();
        row.put("arm", this.settings.arm());
        row.put("mode", this.settings.mode());
        row.put("blast", arena.index());
        row.put("kind", arena.index() == 0 ? "warmup" : "measured");
        row.put("first_in_jvm", blast == this.explosions.getFirst());
        row.put("ignite_tick", ignited);
        row.put("blast_tick", blast.tick());
        row.put("fuse_ticks", fuse);
        row.put("thread", blast.thread());
        row.put("route", blast.route().name().toLowerCase(Locale.ROOT));
        row.put("explode_ms", (blast.endNanos() - blast.startNanos()) / 1e6);
        row.put("explode_start_uptime_ns", this.clock.at(blast.startNanos()));
        row.put("explode_end_uptime_ns", this.clock.at(blast.endNanos()));
        row.put("baseline_p50_ms", baseline / 1e6);
        row.put("prime_tick_ms", this.ticks.nanos(ignited + 1) / 1e6);
        row.put("blast_tick_ms", this.ticks.nanos(blast.tick()) / 1e6);
        row.put("blast_excess_ms", (this.ticks.nanos(blast.tick()) - baseline) / 1e6);
        row.put("blast_gap_ms", this.ticks.gapNanos(blast.tick()) / 1e6);
        for (int next = 1; next <= NEXT_TICKS; next++) {
            row.put("next" + next + "_ms", this.ticks.nanos(blast.tick() + next) / 1e6);
        }

        this.addClasses(arena, blast, row);
        this.rows.add(row);
    }

    /** What the JVM loaded in the explosion itself, and from the end of the tick before to that of the blast's own. */
    private void addClasses(Arena arena, ExplosionLog.Explosion blast, Map<String, @Nullable Object> row) {
        if (this.loads == null) {
            row.put("classes_in_explode", null);
            row.put("classes_in_gap", null);
            return;
        }

        List<Integer> inExplode = this.loads.between(this.clock.at(blast.startNanos()),
                this.clock.at(blast.endNanos()));
        List<Integer> inGap = this.loads.between(this.ticks.endNanos(blast.tick() - 1),
                this.ticks.endNanos(blast.tick()));
        row.put("classes_in_explode", inExplode.size());
        row.put("classes_in_gap", inGap.size());
        for (int load : inGap) {
            this.classes.add(arena.index() + "," + this.loads.uptime(load) + "," + inExplode.contains(load) + ","
                    + this.loads.name(load));
        }
    }

    /** Ordering the arm promises: sham and load see their first explosion at measured blast 1, warmup at arena 0. */
    private void checkOrder() {
        ExplosionLog.Explosion first = this.explosions.getFirst();
        Arena expected = this.arenas.get(this.settings.warmsUp() ? 0 : 1);
        check(first.source() == expected.creeper(), "the JVM's first explosion was not the arm's: " + first);

        Creeper unmeasured = this.arenas.get(0).creeper();
        check(this.settings.warmsUp()
                || this.explosions.stream().noneMatch(explosion -> explosion.source() == unmeasured),
                "arena 0 exploded in the " + this.settings.arm() + " arm");
    }

    /** The observer's route is the measured path: a creeper fuse in the flat entity wave, or vanilla's serial tick. */
    private void checkRoutes() {
        boolean expected = this.settings.ticksInWave();
        for (ExplosionLog.Explosion explosion : this.explosions) {
            boolean inWave = explosion.route() != ExplosionLog.Route.OUTSIDE_ENTITY_WAVE;
            check(inWave == expected, "a blast " + (expected ? "outside" : "inside") + " the entity wave in "
                    + this.settings.mode() + " mode: " + explosion);
        }
    }

    /** {@code blasts.csv}, and {@code blast-classes.csv} if the JVM logged its classes. */
    void write(Path output) throws IOException {
        try (BufferedWriter out = Files.newBufferedWriter(output.resolve("blasts.csv"))) {
            FixtureOutput.line(out, String.join(",", this.rows.getFirst().keySet()));
            for (Map<String, @Nullable Object> row : this.rows) {
                FixtureOutput.line(out, FixtureOutput.csv(row.values()));
            }
        }
        if (this.loads == null) {
            return;
        }

        try (BufferedWriter out = Files.newBufferedWriter(output.resolve("blast-classes.csv"))) {
            FixtureOutput.line(out, "blast,uptime_ns,in_explode,class");
            for (String line : this.classes) {
                FixtureOutput.line(out, line);
            }
        }
    }

    void print() {
        for (Map<String, @Nullable Object> row : this.rows) {
            System.out.println("COLD_EXPLOSION_BLAST " + FixtureOutput.log(row));
        }
        System.out.println("COLD_EXPLOSION_SUMMARY arm=" + this.settings.arm() + " mode=" + this.settings.mode() + " "
                + FixtureOutput.log(this.summary()));
    }

    /** The first measured blast next to the later ones, which are warm in every arm. */
    private Map<String, @Nullable Object> summary() {
        List<Map<String, @Nullable Object>> measured =
                this.rows.subList(this.settings.warmsUp() ? 1 : 0, this.rows.size());
        Map<String, @Nullable Object> first = measured.getFirst();
        List<Map<String, @Nullable Object>> warm = measured.subList(1, measured.size());
        Map<String, @Nullable Object> summary = new LinkedHashMap<>();
        summary.put("firstMeasuredExplodeMs", first.get("explode_ms"));
        summary.put("warmExplodeMedianMs", median(warm, "explode_ms"));
        summary.put("firstMeasuredTickMs", first.get("blast_tick_ms"));
        summary.put("warmTickMedianMs", median(warm, "blast_tick_ms"));
        summary.put("firstMeasuredRoute", first.get("route"));
        return summary;
    }

    /** The upper middle for an even count. */
    private static double median(List<Map<String, @Nullable Object>> rows, String column) {
        double[] values = rows.stream().mapToDouble(row -> (Double) row.get(column)).sorted().toArray();
        return values[values.length / 2];
    }

    /**
     * Saves the run's result.
     *
     * @param readyTick the ID of the tick at whose end the arenas had settled
     * @param armTick   of the one at whose end the arm acted
     * @param armNanos  how long the load-only control took, or 0
     */
    void publish(MinecraftServer server, int readyTick, int armTick, long armNanos) {
        TickScheduler scheduler = LiveServer.vanadium().scheduler();
        Long loaded = this.loads == null ? null : this.loads.firstLoad(ColdExplosionRun.SERVER_EXPLOSION);

        JsonObject body = new JsonObject();
        body.addProperty("arm", this.settings.arm());
        body.addProperty("mode", this.settings.mode());
        body.addProperty("blasts", this.settings.blasts());
        body.addProperty("spacingTicks", this.settings.spacing());
        body.addProperty("filler", this.settings.filler());
        body.addProperty("jfr", this.settings.jfr());
        body.addProperty("classLog", this.settings.classLog());
        body.addProperty("readyTick", readyTick);
        body.addProperty("armTick", armTick);
        body.addProperty("armActionMs", armNanos / 1e6);
        body.addProperty("serverExplosionLoadUptimeNs", loaded);
        body.addProperty("serverExplosionLoadTick", loaded == null ? null : this.ticks.tickAt(loaded));
        body.addProperty("explosionsObserved", this.explosions.size());
        body.addProperty("entityWorkers", scheduler.workerCount());
        body.addProperty("uptimeCalibrationUncertaintyNanos", this.clock.uncertainty());
        body.addProperty("jvmArgs", String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        body.add("summary", FixtureOutput.json(this.summary()));

        JsonArray blasts = new JsonArray();
        for (Map<String, @Nullable Object> row : this.rows) {
            blasts.add(FixtureOutput.json(row));
        }
        body.add("blastResults", blasts);

        check(PerformanceResults.publish(server, scheduler, "cold-explosion", body) != null,
                "the cold-explosion result could not be saved");
    }
}
