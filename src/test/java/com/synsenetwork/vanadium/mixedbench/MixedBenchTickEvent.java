package com.synsenetwork.vanadium.mixedbench;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import org.jspecify.annotations.Nullable;

/**
 * A line of {@code mixed-bench/ticks.csv} on the JFR timeline, committed on the server thread when the tick completes.
 */
@Name("vanadium.MixedBenchTick")
@Label("Mixed Bench Tick")
@Category({"Vanadium", "Mixed Bench"})
@Description("A completed server tick: its ID, vanilla tickServer duration and completion uptime")
@StackTrace(false)
final class MixedBenchTickEvent extends Event {
    @Label("Tick")
    int tick;

    @Label("Phase")
    @Nullable String phase;

    @Label("Window")
    int window;

    @Label("Tick Duration (ns)")
    long tickNanos;

    @Label("Completion Uptime (ns)")
    long endUptimeNanos;
}
