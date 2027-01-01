package com.synsenetwork.vanadium.diagnostics;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import org.jspecify.annotations.Nullable;

/** Jobs that the threads share before a wave ({@code TickScheduler.prepare}). */
@Name("vanadium.Preparation")
@Label("Vanadium Preparation")
@Category("Vanadium")
@Description("Independent preparation jobs run across the worker pool")
@StackTrace(false)
public final class PreparationEvent extends Event {
    @Label("Kind")
    public @Nullable String kind;

    @Label("Jobs")
    public int jobs;

    @Label("Participants")
    public int participants;
}
