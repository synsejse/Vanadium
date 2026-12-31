package com.synsenetwork.vanadium.coldexplosion;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.FixtureProperties;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TickLog;
import com.synsenetwork.vanadium.live.UptimeClock;
import jdk.jfr.Recording;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/** A run of {@link ColdExplosion}: it sets up the world, waits until that has settled and keeps the schedule. */
final class ColdExplosionRun {
    /** When the arm acts, in ticks after readiness. */
    static final int ARM_AT = 100;

    /** When the first measured creeper is ignited, in ticks after readiness. */
    static final int FIRST_AT = 300;
    static final String SERVER_EXPLOSION = "net.minecraft.world.level.ServerExplosion";

    /** Ticks after the last blast. */
    private static final int TAIL = 100;
    private static final int READY_LIMIT = 2400;
    private static final int STABLE_TICKS = 100;
    private static final Path OUTPUT = Path.of("cold-explosion");

    /** Only the fixture's explosions: no spawning, weather or day–night changes, no block damage from mobs. */
    private static final List<String> RULES = List.of("gamerule spawn_mobs false", "gamerule spawn_patrols false",
            "gamerule spawn_wandering_traders false", "gamerule advance_weather false", "weather clear",
            "gamerule advance_time false", "time set 6000", "gamerule mob_griefing false");

    /**
     * The build's {@code cold.*} properties.
     *
     * @param arm      what happens to arena 0: {@code sham}, {@code warmup} or {@code load}
     * @param blasts   how many are measured
     * @param spacing  ticks from one measured ignition to the next
     * @param filler   cows in the pen
     * @param classLog whether the JVM logs every class it loads
     */
    record Settings(String arm, int blasts, int spacing, int filler, boolean classLog) {
        static Settings ofRun() {
            return new Settings(FixtureProperties.text("vanadium.cold.arm"),
                    FixtureProperties.integer("vanadium.cold.blasts"),
                    FixtureProperties.integer("vanadium.cold.spacing"),
                    FixtureProperties.integer("vanadium.cold.filler"),
                    FixtureProperties.flag("vanadium.cold.classLog"));
        }

        /** Whether the JVM's first explosion is arena 0's, before the measured ones. */
        boolean warmsUp() {
            return this.arm.equals("warmup");
        }

        /** {@code enabled}, or {@code serial} for a server without Vanadium's waves. */
        String mode() {
            return Vanadium.config().enabled ? "enabled" : "serial";
        }
    }

    private final MinecraftServer server;
    private final Settings settings = Settings.ofRun();
    private final UptimeClock clock = UptimeClock.calibrate();
    private final TickLog ticks = new TickLog();

    /** Built by {@link #start}. */
    private Arenas arenas;

    /** Null while nothing is recorded. */
    private @Nullable Recording recording;

    /** Ticks since setup. */
    private int readyTicks;

    /** Of these the latest ones in which the number of loaded chunks stayed the same. */
    private int stableTicks;
    private int loadedChunks = -1;

    /** The ID of the tick at whose end everything had settled, or -1. */
    private int readyTick = -1;

    /** Ticks completed since readiness; the schedule's clock. */
    private int elapsed;

    /** The ID of the tick at whose end the arm acted, or -1. */
    private int armTick = -1;

    /** How long the load-only control took; 0 in the other arms. */
    private long armNanos;
    private boolean isDone;

    ColdExplosionRun(MinecraftServer server) {
        this.server = server;
    }

    void start() throws IOException {
        ExplosionLog.prime();
        this.fixRules();
        List<ExplosionLog.Explosion> early = ExplosionLog.explosions();
        check(early.isEmpty(), () -> "an explosion happened before setup: " + early.getFirst());
        this.arenas = new Arenas(this.server.overworld(), this.settings.filler());
        System.out.println("COLD_EXPLOSION_SETUP arm=" + this.settings.arm() + " mode=" + this.settings.mode()
                + " blasts=" + this.settings.blasts() + " spacing=" + this.settings.spacing() + " filler="
                + this.settings.filler() + " classLog=" + this.settings.classLog() + " jfr="
                + LiveServer.isRecorded() + " calibrationUncertaintyNanos=" + this.clock.uncertainty());
        LiveServer.everyTick(this::endTick);
    }

    private void fixRules() {
        for (String rule : RULES) {
            LiveServer.runCommand(this.server, rule);
        }

        GameRules rules = this.server.getGameRules();
        check(!rules.get(GameRules.SPAWN_MOBS) && !rules.get(GameRules.MOB_GRIEFING)
                && !rules.get(GameRules.ADVANCE_TIME) && !this.server.overworld().isRaining(),
                "fixed world rules were not applied");
    }

    private void endTick() throws IOException {
        if (this.isDone) {
            return;
        }

        this.ticks.add(this.server, this.clock.now());
        if (this.readyTick < 0) {
            this.awaitReady();
            return;
        }

        this.elapsed++;
        if (this.elapsed == ARM_AT) {
            this.act();
        }
        if (this.elapsed == ARM_AT + Arena.FUSE && !this.settings.warmsUp()) {
            this.arenas.get(0).creeper().discard();
        }
        int spacing = this.settings.spacing();
        int blasts = this.settings.blasts();
        int sinceFirst = this.elapsed - FIRST_AT;
        if (sinceFirst >= 0 && sinceFirst % spacing == 0 && sinceFirst / spacing < blasts) {
            this.arenas.get(1 + sinceFirst / spacing).ignite(this.server.getTickCount());
        }
        if (sinceFirst == (blasts - 1) * spacing + Arena.FUSE + TAIL) {
            this.finish();
        }
    }

    /** The observer loaded, every fixture mob entity-ticking and the loaded-chunk count unchanged for five seconds. */
    private void awaitReady() {
        this.readyTicks++;
        check(this.readyTicks <= READY_LIMIT, "the arenas did not settle within " + READY_LIMIT + " ticks");
        int chunks = 0;
        for (ServerLevel level : this.server.getAllLevels()) {
            chunks += level.getChunkSource().getLoadedChunksCount();
        }
        this.stableTicks = chunks == this.loadedChunks ? this.stableTicks + 1 : 0;
        this.loadedChunks = chunks;
        if (this.stableTicks < STABLE_TICKS || !this.arenas.areReady()) {
            return;
        }

        this.readyTick = this.server.getTickCount();
        System.out.println("COLD_EXPLOSION_READY ticks=" + this.readyTicks + " loadedChunks=" + chunks);
        if (LiveServer.isRecorded()) {
            this.recording = LiveServer.record();
            // Which classes the first explosion loads, and where they come from.
            this.recording.enable("jdk.ClassLoad").withThreshold(Duration.ZERO).withStackTrace();
            this.recording.enable("jdk.ClassDefine").withStackTrace();
        }
    }

    private void act() {
        this.armTick = this.server.getTickCount();
        if (this.settings.warmsUp()) {
            this.arenas.get(0).ignite(this.armTick);
        } else if (this.settings.arm().equals("load")) {
            this.loadExplosion();
        }
        System.out.println("COLD_EXPLOSION_ARM arm=" + this.settings.arm() + " tick=" + this.armTick + " actionMs="
                + FixtureOutput.format(this.armNanos / 1e6));
    }

    /** The load-only control: {@code ServerExplosion} is loaded and initialised, but nothing explodes. */
    private void loadExplosion() {
        ColdExplosionEvent event = new ColdExplosionEvent();
        event.begin();
        long start = System.nanoTime();
        try {
            Class.forName(SERVER_EXPLOSION, true, ColdExplosion.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
        this.armNanos = System.nanoTime() - start;
        event.end();
        if (event.shouldCommit()) {
            event.tick = this.armTick;
            event.source = "load-only control";
            event.route = ExplosionLog.Route.OUTSIDE_ENTITY_WAVE.name();
            event.commit();
        }
    }

    private void finish() throws IOException {
        this.isDone = true;
        if (this.recording != null) {
            this.recording.stop();
        }
        BlastReport report = new BlastReport(this.settings, this.arenas, new TickSeries(this.ticks), this.clock);
        report.write(Files.createDirectories(OUTPUT));
        try (BufferedWriter out = Files.newBufferedWriter(OUTPUT.resolve("ticks.csv"))) {
            FixtureOutput.line(out, "tick_id,tick_ns,end_uptime_ns");
            for (int i = 0; i < this.ticks.size(); i++) {
                FixtureOutput.line(out,
                        this.ticks.id(i) + "," + this.ticks.durationNanos(i) + "," + this.ticks.endNanos(i));
            }
        }
        report.print();
        report.publish(this.server, this.readyTick, this.armTick, this.armNanos);
        this.arenas.close();
        System.out.println("COLD_EXPLOSION_PASSED arm=" + this.settings.arm() + " mode=" + this.settings.mode()
                + " blasts=" + this.settings.blasts());
        LiveServer.finish(this.server, "coldExplosion");
    }
}
