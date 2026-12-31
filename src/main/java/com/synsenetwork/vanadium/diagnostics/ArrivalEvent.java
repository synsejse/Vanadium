package com.synsenetwork.vanadium.diagnostics;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** The search for the place where somebody arrives ({@code ArrivalSearches}), from its start to its end. */
@Name("vanadium.Arrival")
@Label("Vanadium Arrival")
@Category("Vanadium")
@Description("Someone waited for the place behind a portal or for the one where they respawn; the server did not")
@StackTrace(false)
public final class ArrivalEvent extends Event {
    @Label("Attempts")
    @Description("How often the search for the place started, once more for each thing that was not loaded")
    public int attempts;

    @Label("Preparation")
    @Description("Loaded the place for a traveller who had not left yet")
    public boolean isPreparation;
}
