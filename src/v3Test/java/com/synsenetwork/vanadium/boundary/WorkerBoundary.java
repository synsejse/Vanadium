package com.synsenetwork.vanadium.boundary;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.WorkerTurns;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.StructureManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Keeps the workers out of the live world in a live run. The mixins of the fixtures ask it at the head of Minecraft's
 * methods, so a worker fails there before it waits for the server thread or changes anything. It also finds what the
 * scan of {@link TurnBoundaryTest} can't follow: callbacks, injected code and Minecraft's own generation.
 *
 * <p>A breach ends the run, also if somebody catches it. Static, because mixins ask it and a live process has only one
 * server. Any thread.
 *
 * <p>It also gives a check's own thread structures apart from the level's, which belong to the server thread.
 */
public final class WorkerBoundary {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** What {@code LiveServer} writes once a run has passed. */
    private static final Path PASSED = Path.of("vanadium-live-passed.txt");

    /** Behind the phase of {@code SERVER_STOPPED} in which the run passes. */
    private static final Identifier VERDICT = Identifier.fromNamespaceAndPath("vanadium_worker_boundary", "verdict");

    /** Bound while a check breaks a rule on purpose, on its thread. Only asked once there is a breach. */
    private static final ScopedValue<Boolean> PROVOKED = ScopedValue.newInstance();

    /** What every level has for its structures on the thread that has bound it. */
    private static final ScopedValue<StructureManager> PRIVATE_STRUCTURES = ScopedValue.newInstance();

    private static final AtomicReference<@Nullable WorkerBreach> FIRST = new AtomicReference<>();

    private WorkerBoundary() {
    }

    /**
     * As the fixture's mod is initialized. A breach may come after the last check, while the server saves and stops.
     * So the verdict is taken back after the last turn, without an exception that would cut the shutdown short.
     */
    public static void watch() {
        ServerLifecycleEvents.SERVER_STOPPED.addPhaseOrdering(Event.DEFAULT_PHASE, VERDICT);
        ServerLifecycleEvents.SERVER_STOPPED.register(VERDICT, _ -> withdrawIfBroken());
    }

    private static void withdrawIfBroken() {
        WorkerBreach breach = FIRST.get();
        if (breach == null) {
            return;
        }

        LOGGER.error("The live run fails, because a worker has touched the live world", breach);
        try {
            Files.deleteIfExists(PASSED);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** At the head of a method that no worker may call. */
    public static void keepOut(String access) {
        if (WorkerTurns.isWorker()) {
            throw breach(access, "");
        }
    }

    /** {@link #keepOut} for a method that is about one chunk, in chunk coordinates. */
    public static void keepOutOfChunk(String access, int chunkX, int chunkZ) {
        if (WorkerTurns.isWorker()) {
            throw breach(access, " for the chunk [" + chunkX + ", " + chunkZ + "]");
        }
    }

    private static WorkerBreach breach(String access, String detail) {
        TurnPool.RunningTurn turn = WorkerTurns.current();
        WorkerBreach breach = new WorkerBreach(access, detail,
                turn == null ? "nobody" : String.valueOf(turn.handle().turn()));
        if (PROVOKED.isBound()) {
            return breach;
        }

        LOGGER.error("A worker has touched the live world", breach);
        FIRST.compareAndSet(null, breach);
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.server().halt(false);
        }
        return breach;
    }

    /**
     * Breaks a rule on purpose, on a worker, and returns what the guard threw. It doesn't count as a breach of the
     * run. Fails if the guard lets the worker pass, so the action must do no harm then.
     */
    static WorkerBreach provoke(String access, Runnable action) {
        if (!WorkerTurns.isWorker()) {
            throw new IllegalStateException("only a worker can break the rule about " + access);
        }

        try {
            ScopedValue.where(PROVOKED, true).run(action);
        } catch (WorkerBreach breach) {
            if (!breach.access().equals(access)) {
                throw new AssertionError("the guard of " + access + " let a worker pass, up to " + breach.access(),
                        breach);
            }
            return breach;
        }
        throw new AssertionError("the guard of " + access + " let a worker pass");
    }

    /**
     * Runs vanilla's code on this thread with a structure manager of its own, whichever level it asks for one. The
     * levels keep theirs, and no other thread sees this one.
     */
    public static <T extends @Nullable Object> T withStructures(StructureManager structures, Supplier<T> action) {
        return ScopedValue.where(PRIVATE_STRUCTURES, structures).call(action::get);
    }

    /** Of {@link #withStructures}, or null on a thread that uses the level's. */
    public static @Nullable StructureManager privateStructures() {
        return PRIVATE_STRUCTURES.isBound() ? PRIVATE_STRUCTURES.get() : null;
    }

    /** The first one that no check provoked, or null. */
    static @Nullable WorkerBreach first() {
        return FIRST.get();
    }
}
