package com.synsenetwork.vanadium.diagnostics

import jdk.jfr.Category
import jdk.jfr.Description
import jdk.jfr.Event
import jdk.jfr.Label
import jdk.jfr.Name
import jdk.jfr.StackTrace
import jdk.jfr.Threshold

/**
 * JFR events for Vanadium's parallel sections. With no recording running each costs a branch and its
 * object, so no disabled-event guard is kept: about 48 bytes per wave, which was 0.00-0.01% of a sprinting
 * brawl600 server's sampled allocation (`benchScheduler` and JFR allocation samples, #34, 2026-11-19).
 * They share a timeline with JFR's monitor, park and allocation events.
 * Inspect with JDK Mission Control or `jfr print --events vanadium.* <recording.jfr>`.
 */
@Name("vanadium.ServerTick")
@Label("Vanadium Server Tick")
@Category("Vanadium")
@Description("Server tick work, from START_SERVER_TICK to END_SERVER_TICK (idle time excluded)")
@StackTrace(false)
class ServerTickEvent : Event()

@Name("vanadium.Wave")
@Label("Vanadium Stage Wave")
@Category("Vanadium")
@Description("One stage's neighborhood-exclusion wave; the server thread participates")
@StackTrace(false)
class WaveEvent : Event() {
    @field:Label("Stage")
    @JvmField var stage: String? = null

    @field:Label("Regions")
    @JvmField var regions = 0

    @field:Label("Tasks")
    @JvmField var tasks = 0

    @field:Label("Participants")
    @field:Description("Threads that can claim regions, including the server thread")
    @JvmField var participants = 0

    @field:Label("Isolation")
    @field:Description("Chunks between regions that may run at the same time")
    @JvmField var isolation = 0
}

@Name("vanadium.Preparation")
@Label("Vanadium Preparation")
@Category("Vanadium")
@Description("Independent preparation jobs run across the worker pool")
@StackTrace(false)
class PreparationEvent : Event() {
    @field:Label("Kind")
    @JvmField var kind: String? = null

    @field:Label("Jobs")
    @JvmField var jobs = 0

    @field:Label("Participants")
    @JvmField var participants = 0
}

@Name("vanadium.ChunkWait")
@Label("Vanadium Chunk Wait")
@Category("Vanadium")
@Description("The server thread did nothing but wait for a chunk; the stack trace shows what needed it")
@StackTrace(true)
@Threshold("1 ms")
class ChunkWaitEvent : Event() {
    @field:Label("Chunk X")
    @JvmField var x = 0

    @field:Label("Chunk Z")
    @JvmField var z = 0

    @field:Label("Status")
    @JvmField var status: String? = null
}

@Name("vanadium.ChunkMiss")
@Label("Vanadium Chunk Miss")
@Category("Vanadium")
@Description("A tick, a block update or a search ended because this chunk was not loaded; the stack trace shows what needed it")
@StackTrace(true)
class ChunkMissEvent : Event() {
    @field:Label("Chunk X")
    @JvmField var x = 0

    @field:Label("Chunk Z")
    @JvmField var z = 0

    @field:Label("Status")
    @JvmField var status: String? = null
}

@Name("vanadium.Arrival")
@Label("Vanadium Arrival")
@Category("Vanadium")
@Description("Someone waited for the place behind a portal or for the one where they respawn; the server did not")
@StackTrace(false)
class ArrivalEvent : Event() {
    @field:Label("Attempts")
    @field:Description("How often the search for the place started, once more for each thing that was not loaded")
    @JvmField var attempts = 0

    @field:Label("Preparation")
    @field:Description("Loaded the place for a traveller who had not left yet")
    @JvmField var isPreparation = false
}
