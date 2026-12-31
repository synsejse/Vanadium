package com.synsenetwork.vanadium.diagnostics;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * One server tick's work. Like the other JFR events in this package it shares a timeline with JFR's monitor, park and
 * allocation events. Inspect them with JDK Mission Control or
 * {@code jfr print --events vanadium.* <recording.jfr>}.
 */
@Name("vanadium.ServerTick")
@Label("Vanadium Server Tick")
@Category("Vanadium")
@Description("Server tick work, from START_SERVER_TICK to END_SERVER_TICK (idle time excluded)")
@StackTrace(false)
public final class ServerTickEvent extends Event {
}
