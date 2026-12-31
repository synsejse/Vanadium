package com.synsenetwork.vanadium.mixedbench;

import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.TickLog;
import com.synsenetwork.vanadium.live.UptimeClock;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/**
 * When the ticks of a run completed and when its phases and windows began and ended: {@code ticks.csv},
 * {@code boundaries.csv} and a JFR event for each of their lines. All times are on the clock of {@code -Xlog}'s uptime
 * decorations.
 */
final class MixedBenchTimeline {
    /** The window of what lies outside the windows. */
    static final int NO_WINDOW = -1;

    private final MinecraftServer server;
    private final UptimeClock clock;

    /** The ticks since the last boundary, which aren't in the file yet. */
    private final TickLog ticks = new TickLog();

    /** Nothing is written until {@link #open}. */
    private Writer ticksCsv = Writer.nullWriter();
    private Writer boundariesCsv = Writer.nullWriter();

    MixedBenchTimeline(MinecraftServer server, UptimeClock clock) {
        this.server = server;
        this.clock = clock;
    }

    /** Creates both files. */
    void open(Path directory) throws IOException {
        this.ticksCsv = Files.newBufferedWriter(directory.resolve("ticks.csv"));
        FixtureOutput.line(this.ticksCsv, "phase,window,tick_id,tick_ns,end_uptime_ns");
        this.boundariesCsv = Files.newBufferedWriter(directory.resolve("boundaries.csv"));
        FixtureOutput.line(this.boundariesCsv,
                "boundary,window,tick_id,tick_end_uptime_ns,mark_uptime_ns,work_before_row_ns,epoch_us");
    }

    TickLog ticks() {
        return this.ticks;
    }

    /** Notes the tick that has just completed, at {@code end}. */
    void addTick(String phase, int window, long end) {
        int tick = this.server.getTickCount();
        long nanos = this.server.getTickTimesNanos()[tick % 100];
        this.ticks.add(tick, nanos, end);

        MixedBenchTickEvent event = new MixedBenchTickEvent();
        if (event.isEnabled()) {
            event.tick = tick;
            event.phase = phase;
            event.window = window;
            event.tickNanos = nanos;
            event.endUptimeNanos = end;
            event.commit();
        }
    }

    /** Writes the buffered ticks of the phase (or window) that just ended. */
    void flushTicks(String phase, int window) throws IOException {
        for (int i = 0; i < this.ticks.size(); i++) {
            FixtureOutput.line(this.ticksCsv, phase + "," + window + "," + this.ticks.id(i) + ","
                    + this.ticks.durationNanos(i) + "," + this.ticks.endNanos(i));
        }
        this.ticksCsv.flush();
        this.ticks.clear();
    }

    /**
     * One row of {@code boundaries.csv}: the last completed tick and its completion {@code end}, when this boundary's
     * server-thread work began ({@code mark}) and the time from then until this row (the work done before calling this:
     * tick and window files, counter snapshots that end a window, starting JFR). Writing this row and its JFR event,
     * and whatever the caller does afterwards (the next window's counter snapshot, the end of the run), are not
     * included.
     */
    void addBoundary(String name, int window, long end, long mark) throws IOException {
        long work = this.clock.now() - mark;
        Instant wall = Instant.now();
        long epochMicros = wall.getEpochSecond() * 1_000_000 + wall.getNano() / 1000;
        int tick = this.server.getTickCount();
        FixtureOutput.line(this.boundariesCsv,
                name + "," + window + "," + tick + "," + end + "," + mark + "," + work + "," + epochMicros);
        this.boundariesCsv.flush();

        MixedBenchBoundaryEvent event = new MixedBenchBoundaryEvent();
        if (event.isEnabled()) {
            event.boundary = name;
            event.window = window;
            event.tick = tick;
            event.endUptimeNanos = end;
            event.commit();
        }
    }

    void closeTicks() throws IOException {
        this.ticksCsv.close();
    }

    void closeBoundaries() throws IOException {
        this.boundariesCsv.close();
    }
}
