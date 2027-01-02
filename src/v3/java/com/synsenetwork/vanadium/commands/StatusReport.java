package com.synsenetwork.vanadium.commands;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.due.DueProgress;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.projectile.FlightProgress;
import com.synsenetwork.vanadium.randomtick.RandomTickProgress;
import com.synsenetwork.vanadium.runtime.TurnFailure;
import com.synsenetwork.vanadium.session.ConnectionAccess;
import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.turn.PoolUsage;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * The text of {@code /vanadium status}. It reads what the systems count anyway and waits for nobody, so its numbers
 * are from slightly different moments. Server thread.
 *
 * <p>The lines about the workers need no Minecraft server and are visible for tests.
 */
final class StatusReport {
    private static final double NANOS_PER_MILLISECOND = 1e6;
    private static final long NANOS_PER_SECOND = 1_000_000_000;
    private static final double BYTES_PER_MEBIBYTE = 1 << 20;

    private StatusReport() {
    }

    /**
     * @param recent what the workers did lately
     * @param since  when that begins, in words
     */
    static Component of(VanadiumServer vanadium, PoolUsage recent, String since) {
        MinecraftServer server = vanadium.server();
        TurnPool pool = vanadium.turns();
        long tickNanos = server.tickRateManager().nanosecondsPerTick();
        List<Component> lines = List.of(
                workers(pool, recent, since),
                turns(recent),
                waits(recent),
                running(pool.runningTurns(), tickNanos),
                waiting(pool, tickNanos),
                serverThread(server.getAverageTickTimeNanos(), tickNanos),
                worlds(server),
                results(server),
                generation(vanadium.generation()),
                output(server));

        String version = FabricLoader.getInstance().getModContainer("vanadium")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString())
                .orElse("?");
        MutableComponent report = Component.literal("Vanadium " + version + " — ").append(vanadium.clock().isFrozen()
                ? Component.literal("simulation frozen").withStyle(ChatFormatting.YELLOW)
                : Component.literal(format("simulation runs at %.1f ticks/s", server.tickRateManager().tickrate()))
                        .withStyle(ChatFormatting.GREEN));
        for (Component line : lines) {
            report.append("\n  ").append(line);
        }
        return report;
    }

    static Component workers(TurnPool pool, PoolUsage recent, String since) {
        return Component.literal(format(
                "Workers: %d (up to %d for long work) · on average %.1f busy, %d used, in the %.1f s since %s",
                pool.workerCount(), pool.backgroundWorkerCount(), recent.averageBusyWorkers(), recent.usedWorkers(),
                recent.seconds(), since));
    }

    static Component turns(PoolUsage recent) {
        return Component.literal(format("Turns per second: connections %.1f, players %.1f, others %.1f, long work %.1f",
                recent.turnsPerSecond(TurnPriority.SESSION), recent.turnsPerSecond(TurnPriority.PLAYER),
                recent.turnsPerSecond(TurnPriority.ORDINARY), recent.turnsPerSecond(TurnPriority.BACKGROUND)));
    }

    /** What 99 of 100 turns that began lately did not exceed. Who still waits is missing: see {@link #waiting}. */
    static Component waits(PoolUsage recent) {
        return Component.literal("Wait before a turn, p99: connections " + wait(recent, TurnPriority.SESSION)
                + ", players " + wait(recent, TurnPriority.PLAYER) + ", others " + wait(recent, TurnPriority.ORDINARY)
                + ", long work " + wait(recent, TurnPriority.BACKGROUND));
    }

    private static String wait(PoolUsage recent, TurnPriority priority) {
        return recent.begunTurns(priority) == 0 ? "none began" : duration(recent.delayQuantile(priority, 0.99));
    }

    /** Names the turn that has run for longest. One that isn't long work stands out once it takes over a tick. */
    static Component running(List<TurnPool.RunningTurn> turns, long tickNanos) {
        if (turns.isEmpty()) {
            return Component.literal("Running now: no turn");
        }

        TurnPool.RunningTurn longest = turns.getFirst();
        for (TurnPool.RunningTurn turn : turns) {
            if (turn.nanos() > longest.nanos()) {
                longest = turn;
            }
        }
        MutableComponent owner = Component.literal("longest " + duration(longest.nanos()) + " on worker "
                + (longest.worker() + 1) + ": " + TurnFailure.describeOwner(longest.handle()));
        if (longest.nanos() > tickNanos && longest.handle().priority() != TurnPriority.BACKGROUND) {
            owner.withStyle(ChatFormatting.YELLOW);
        }
        return Component.literal("Running now: " + turns.size() + " · ").append(owner);
    }

    /**
     * Names the owner that has waited for longest. Long work may wait for its part of the workers, so it is only named
     * if nobody else waits, and only others stand out once they wait for over a tick.
     */
    static Component waiting(TurnPool pool, long tickNanos) {
        int longWork = pool.waitingOwners(TurnPriority.BACKGROUND);
        int others = pool.waitingOwners(TurnPriority.SESSION) + pool.waitingOwners(TurnPriority.PLAYER)
                + pool.waitingOwners(TurnPriority.ORDINARY);
        MutableComponent line = Component.literal("Waiting for a worker: " + others + ", and " + longWork
                + " with long work · " + pool.ownerCount() + " admitted");

        TurnPool.WaitingOwner longest = longestWaiting(pool);
        if (longest == null) {
            return line;
        }
        // Its turn may have begun meanwhile, so an owner describes itself only by what any thread may read.
        MutableComponent owner = Component.literal("longest " + duration(longest.nanos()) + ": "
                + TurnFailure.describeOwner(longest.handle()));
        if (longest.nanos() > tickNanos && longest.handle().priority() != TurnPriority.BACKGROUND) {
            owner.withStyle(ChatFormatting.YELLOW);
        }
        return line.append(" · ").append(owner);
    }

    private static TurnPool.@Nullable WaitingOwner longestWaiting(TurnPool pool) {
        TurnPool.WaitingOwner longest = null;
        for (TurnPriority priority : TurnPriority.values()) {
            if (priority == TurnPriority.BACKGROUND) {
                continue;
            }

            TurnPool.WaitingOwner waiting = pool.longestWaiting(priority);
            if (waiting != null && (longest == null || waiting.nanos() > longest.nanos())) {
                longest = waiting;
            }
        }
        return longest == null ? pool.longestWaiting(TurnPriority.BACKGROUND) : longest;
    }

    private static Component serverThread(long averageNanos, long tickNanos) {
        MutableComponent average = Component.literal(duration(averageNanos));
        if (averageNanos > tickNanos) {
            average.withStyle(ChatFormatting.YELLOW);
        }
        return Component.literal("Server thread: ").append(average)
                .append(" per tick on average, of " + duration(tickNanos));
    }

    private static Component worlds(MinecraftServer server) {
        int worlds = 0;
        int mobs = 0;
        for (ServerLevel level : server.getAllLevels()) {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null) {
                worlds++;
                mobs += simulation.mobs().adoptedCount();
            }
        }
        return Component.literal("Worlds: " + worlds + " · mobs on workers: " + mobs);
    }

    /** What the worlds that are loaded got from the workers, and what Minecraft had to do after all. */
    private static Component results(MinecraftServer server) {
        long transfers = 0;
        long refused = 0;
        long full = 0;
        long arrowSteps = 0;
        long repeatedSteps = 0;
        long ticks = 0;
        long orderedTicks = 0;
        long randomTicks = 0;
        long missed = 0;
        for (ServerLevel level : server.getAllLevels()) {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation == null) {
                continue;
            }

            transfers += simulation.machines().installedTransfers();
            refused += simulation.machines().refusedTransfers();
            full += simulation.machines().pausedHoppers();
            FlightProgress arrows = simulation.arrows().progress();
            arrowSteps += arrows.handedOver();
            repeatedSteps += arrows.repeated();
            DueProgress blocks = simulation.due().blocks();
            DueProgress fluids = simulation.due().fluids();
            ticks += blocks.admitted() + fluids.admitted();
            orderedTicks += blocks.admittedFromTurns() + fluids.admittedFromTurns();
            RandomTickProgress random = simulation.randomTicks().progress();
            randomTicks += random.ticked();
            missed += random.missed();
        }
        return Component.literal("From workers since the worlds loaded: " + transfers + " hopper transfers ("
                + refused + " refused, " + full + " pauses at capacity), "
                + arrowSteps + " arrow steps (" + repeatedSteps + " more by Minecraft), the order of " + orderedTicks
                + " of " + ticks + " scheduled ticks, " + randomTicks + " random positions visited ("
                + missed + " chunk ticks missed while waiting for draws)");
    }

    private static Component generation(GenerationTurns generation) {
        GenerationTurns.Progress structures = generation.progress(GenerationTurns.Step.STRUCTURES);
        GenerationTurns.Progress references = generation.progress(GenerationTurns.Step.REFERENCES);
        GenerationTurns.Progress biomes = generation.progress(GenerationTurns.Step.BIOMES);
        GenerationTurns.Progress terrain = generation.progress(GenerationTurns.Step.TERRAIN);
        long finished = structures.finished() + references.finished() + biomes.finished() + terrain.finished();
        return Component.literal("Chunk generation: " + structures.outstanding() + " structure starts, "
                + references.outstanding() + " reference, "
                + biomes.outstanding() + " biome and " + terrain.outstanding() + " terrain jobs left, "
                + finished + " done since the start");
    }

    /** What Vanadium itself sends. Minecraft's own packets don't go through these queues. */
    private static Component output(MinecraftServer server) {
        int connections = 0;
        int stalled = 0;
        long packets = 0;
        long bytes = 0;
        // On a dedicated server only the server thread changes this list.
        for (Connection connection : server.getConnection().getConnections()) {
            PacketOutput output = ((ConnectionAccess) connection).vanadium$output();
            if (output == null) {
                continue;
            }

            connections++;
            packets += output.queuedPackets();
            bytes += output.queuedBytes();
            if (output.isStalled()) {
                stalled++;
            }
        }

        MutableComponent line = Component.literal(format("Output: %d packets (%.1f MiB) queued for %d players",
                packets, bytes / BYTES_PER_MEBIBYTE, connections));
        if (stalled > 0) {
            line.append(Component.literal(" · waiting for " + stalled + " to read").withStyle(ChatFormatting.YELLOW));
        }
        return line;
    }

    private static String duration(long nanos) {
        return nanos < NANOS_PER_SECOND
                ? format("%.1f ms", nanos / NANOS_PER_MILLISECOND)
                : format("%.1f s", (double) nanos / NANOS_PER_SECOND);
    }

    private static String format(String pattern, Object... values) {
        return String.format(Locale.ROOT, pattern, values);
    }
}
