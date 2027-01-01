package com.synsenetwork.vanadium.mixedbench;

import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.TickLog;
import com.synsenetwork.vanadium.live.UptimeClock;
import net.minecraft.server.MinecraftServer;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/**
 * When the ticks of a run completed and when its phases and windows began and ended: {@code ticks.csv} and
 * {@code boundaries.csv}. All times are on the clock of {@code -Xlog}'s uptime decorations.
 */
final class MixedBenchTimeline {
    /** The window of what lies outside the windows. */
    static final int NO_WINDOW = -1;

    private final MinecraftServer server;
    private final UptimeClock clock;

    /** The ticks since the last boundary, which aren't in the file yet. */
    private final TickLog ticks = new TickLog();

    private final BufferedWriter ticksCsv;
    private final BufferedWriter boundariesCsv;

    /** @param directory where both files go */
    MixedBenchTimeline(MinecraftServer server, UptimeClock clock, Path directory) throws IOException {
        this.server = server;
        this.clock = clock;
        this.ticksCsv = Files.newBufferedWriter(directory.resolve("ticks.csv"));
        FixtureOutput.line(this.ticksCsv, "phase,window,tick_id,tick_ns,end_uptime_ns");
        this.boundariesCsv = Files.newBufferedWriter(directory.resolve("boundaries.csv"));
        FixtureOutput.line(this.boundariesCsv,
                "boundary,window,tick_id,tick_end_uptime_ns,mark_uptime_ns,work_before_row_ns,epoch_us");
    }

    TickLog ticks() {
        return this.ticks;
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
     * tick and window files, counter snapshots that end a window, starting JFR). Writing this row and whatever the
     * caller does afterwards (the next window's counter snapshot, the end of the run) are not included.
     */
    void addBoundary(String name, int window, long end, long mark) throws IOException {
        long work = this.clock.now() - mark;
        Instant wall = Instant.now();
        long epochMicros = wall.getEpochSecond() * 1_000_000 + wall.getNano() / 1000;
        FixtureOutput.line(this.boundariesCsv, name + "," + window + "," + this.server.getTickCount() + "," + end
                + "," + mark + "," + work + "," + epochMicros);
        this.boundariesCsv.flush();
    }

    void close() throws IOException {
        this.ticksCsv.close();
        this.boundariesCsv.close();
    }
}
