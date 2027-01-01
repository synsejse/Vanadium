package com.synsenetwork.vanadium.diagnostics;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import org.jspecify.annotations.Nullable;

/**
 * One stage's wave. With no recording running an event costs a branch and its object, so no disabled-event guard is
 * kept: about 48 bytes per wave, which was 0.00-0.01% of a sprinting brawl600 server's sampled allocation
 * ({@code benchScheduler} and JFR allocation samples, #34, 2026-11-19).
 */
@Name("vanadium.Wave")
@Label("Vanadium Stage Wave")
@Category("Vanadium")
@Description("One stage's wave, which the server thread takes part in")
@StackTrace(false)
public final class WaveEvent extends Event {
    @Label("Stage")
    public @Nullable String stage;

    @Label("Regions")
    public int regions;

    @Label("Tasks")
    public int tasks;

    @Label("Participants")
    @Description("Threads that can claim regions, including the server thread")
    public int participants;

    @Label("Isolation")
    @Description("Chunks between regions that may run at the same time; 0 for a wave without regions")
    public int isolation;
}
