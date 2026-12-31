package com.synsenetwork.vanadium.mixedbench;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import org.jspecify.annotations.Nullable;

/** A line of {@code mixed-bench/boundaries.csv} on the JFR timeline, committed on the server thread. */
@Name("vanadium.MixedBenchBoundary")
@Label("Mixed Bench Boundary")
@Category({"Vanadium", "Mixed Bench"})
@Description("A phase or window boundary of the mixed benchmark")
@StackTrace(false)
final class MixedBenchBoundaryEvent extends Event {
    @Label("Boundary")
    @Nullable String boundary;

    @Label("Window")
    int window;

    @Label("Last Completed Tick")
    int tick;

    @Label("Tick Completion Uptime (ns)")
    long endUptimeNanos;
}
