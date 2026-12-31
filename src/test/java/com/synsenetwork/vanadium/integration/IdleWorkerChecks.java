package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TestPlayer;
import com.synsenetwork.vanadium.tick.IdleWorkers;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * {@code idleWorkers} against the real server at 20 TPS: {@code /vanadium set} switches between all three modes, and
 * from the next tick the pool parks its workers between ticks ({@code lean}, {@code balanced}) or keeps them spinning
 * ({@code hot}), and arms the server thread's spin for the next tick ({@code balanced}, {@code hot}) or not
 * ({@code lean}). A frozen server keeps ticking, but as vanilla it ticks only players and the vehicles carrying them,
 * serially: with tracking serial too it runs nothing in parallel, so even {@code hot} parks everything and leaves the
 * server thread unarmed, until {@code /tick step} runs the entity wave again. Worker threads are observed only by their
 * state: spinning is runnable, parked is waiting.
 */
final class IdleWorkerChecks {
    private static final ChunkPos CHUNK = new ChunkPos(40, -40);
    private static final BlockPos CENTER = CHUNK.getMiddleBlockPosition(CrowdChecks.FLOOR_Y + 1);
    private static final int MOBS = 96;

    /** How long after a tick ends workers may take to park, or must keep spinning. */
    private static final Duration SETTLE_TIME = Duration.ofMillis(20);

    private final ServerLevel level;
    private final MinecraftServer server;
    private final ServerTickRateManager tickRate;
    private final VanadiumServer vanadium = LiveServer.vanadium();

    /** The options before the checks. */
    private final String originalMode = Vanadium.config().idleWorkers;
    private final boolean originalTracking = Vanadium.config().parallelTracking;

    /** The first one is ridden. */
    private final List<Mob> mobs = new ArrayList<>();
    private List<Thread> workers = List.of();
    private @Nullable TestPlayer rider;

    /** Each pig's ticks when the game froze, or when it was told to step. */
    private final Map<Mob, Integer> frozenAt = new HashMap<>();

    /** Frozen ticks since then; -1 before the game froze. */
    private int frozenTicks = -1;

    /** Frozen ticks in a row with nothing armed and every worker parked. */
    private int parkedTicks;

    /** Whether a stepped tick ran the entity wave. */
    private boolean hasSteppedInParallel;

    IdleWorkerChecks(ServerLevel level) {
        this.level = level;
        this.server = level.getServer();
        this.tickRate = this.server.tickRateManager();
    }

    void schedule(TickedChecks checks) {
        checks.then("idle workers: force a chunk and build a pen", () -> {
            check(this.level.setChunkForced(CHUNK.x(), CHUNK.z(), true), "could not force idle-worker chunk");
            this.level.getChunk(CHUNK.x(), CHUNK.z());
            CrowdChecks.buildPen(this.level, CHUNK);
            this.workers = Thread.getAllStackTraces().keySet().stream()
                    .filter(thread -> thread.getName().startsWith("Vanadium-Worker-")).toList();
            int expected = this.vanadium.scheduler().workerCount();
            check(this.workers.size() == expected, "found " + this.workers.size() + " of " + expected + " workers");
        });

        checks.awaitAsync("idle workers: the pen to tick entities", 100, () ->
                this.level.isPositionEntityTicking(CENTER));
        checks.then("idle workers: spawn enough mobs for parallel entity waves", this::spawnMobs);
        for (IdleWorkers mode : List.of(IdleWorkers.HOT, IdleWorkers.BALANCED, IdleWorkers.LEAN, IdleWorkers.HOT)) {
            checks.then("idle workers: set " + mode, () -> this.set(mode));
            checks.awaitAsync("idle workers: " + mode + " between paced ticks", 100, () -> this.behavesAs(mode));
        }
        this.scheduleFrozen(checks);

        // Paced so setFrozen(false) runs outside a sprint; ending a sprint would otherwise restore
        // previousIsFrozen=true.
        checks.awaitAsync("idle workers: unfreeze and restore", 1, () -> {
            this.restore();
            System.out.println("IDLE_WORKER_CHECKS_PASSED");
            return true;
        });
    }

    private void spawnMobs() {
        for (int i = 0; i < MOBS; i++) {
            Mob mob = Objects.requireNonNull(EntityTypes.PIG.create(this.level, EntitySpawnReason.COMMAND));
            mob.setPos(CENTER.getX() + 0.5 + i % 10 - 4.5, CENTER.getY(), CENTER.getZ() + 0.5 + i / 10 - 4.5);
            mob.setPersistenceRequired();
            check(this.level.addFreshEntity(mob), "could not add " + mob);
            this.mobs.add(mob);
        }
    }

    private void set(IdleWorkers mode) {
        String command = "vanadium set idleWorkers " + mode.configName();
        check(LiveServer.runCommand(this.server, command) == 1, "/" + command + " failed");
        check(Vanadium.config().idleWorkersMode() == mode, "/" + command + " did not set the option");
    }

    /** Applied at the next tick start; a tick that ran nothing in parallel arms nothing, so wait for one. */
    private boolean behavesAs(IdleWorkers mode) {
        if (this.vanadium.idleWorkers() != mode) {
            return false;
        }

        long armedNanos = this.vanadium.serverSpin().armedWindowNanos();
        return switch (mode) {
            case LEAN -> armedNanos == 0 && this.allPark();
            case BALANCED -> armedNanos > 0 && this.allPark();
            case HOT -> armedNanos == Long.MAX_VALUE && this.someKeepSpinning();
        };
    }

    /** Whether every worker is parked within the time to settle: none may still be spinning towards the next tick. */
    private boolean allPark() {
        long deadline = System.nanoTime() + SETTLE_TIME.toNanos();
        while (!this.workers.stream().allMatch(worker -> worker.getState() == Thread.State.WAITING)) {
            if (System.nanoTime() - deadline > 0) {
                return false;
            }

            Thread.onSpinWait();
        }
        return true;
    }

    /** Whether some worker is still runnable (spinning) after that time, when a parking one would be long parked. */
    private boolean someKeepSpinning() {
        try {
            Thread.sleep(SETTLE_TIME);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return this.workers.stream().anyMatch(worker -> worker.getState() == Thread.State.RUNNABLE);
    }

    private void scheduleFrozen(TickedChecks checks) {
        checks.then("idle workers: a player rides one pig", () -> {
            this.rider = TestPlayer.joinRecording(this.level, "IdleRider", Vec3.atBottomCenterOf(CENTER));
            Mob ridden = this.mobs.getFirst();
            check(this.rider.player().startRiding(ridden, true, false), "the player could not ride " + ridden);
        });

        checks.awaitAsync("idle workers: a frozen hot server keeps ticking", 100, () -> {
            // Frozen here, in a paced step: ending a sprint restores the frozen state it began with. The game stops
            // running normally from the next tick.
            if (this.frozenTicks < 0) {
                this.tickRate.setFrozen(true);
            }
            check(this.tickRate.isFrozen(), "the server unfroze");
            this.frozenTicks++;
            if (this.frozenTicks == 1) {
                this.noteTicks();
            }
            return this.frozenTicks >= 3;
        });

        checks.awaitAsync("idle workers: a frozen hot server ticks only the ridden pig, and nothing in parallel", 100,
                this::isParkedWhileFrozen);

        // Paced like the frozen steps: an unpaced step sprints, which unfreezes the game until the sprint ends.
        checks.awaitAsync("idle workers: step two ticks", 1, () -> {
            check(LiveServer.runCommand(this.server, "tick step 2") == 1, "/tick step 2 failed");
            this.noteTicks();
            return true;
        });

        checks.awaitAsync("idle workers: stepped ticks run the entity wave on hot workers", 20, this::hasStepped);
    }

    private void noteTicks() {
        for (Mob mob : this.mobs) {
            this.frozenAt.put(mob, mob.tickCount);
        }
    }

    /** The pig's ticks since they were last noted. */
    private int pigTicks(Mob mob) {
        return mob.tickCount - this.frozenAt.get(mob);
    }

    private boolean isParkedWhileFrozen() {
        check(this.tickRate.isFrozen(), "the server unfroze");
        this.frozenTicks++;
        // Frozen pigs never tick; the one carrying a player does, every tick, as in vanilla.
        check(this.mobs.stream().skip(1).allMatch(mob -> this.pigTicks(mob) == 0), "a frozen pig ticked");
        int riddenTicks = this.pigTicks(this.mobs.getFirst());
        check(riddenTicks == this.frozenTicks - 1,
                "the ridden pig ticked " + riddenTicks + " of " + (this.frozenTicks - 1) + " frozen ticks");

        // Entities no longer wake workers while frozen; tracking (vanilla's work too) is made serial so nothing else
        // does.
        VanadiumConfig config = Vanadium.config();
        if (config.parallelTracking) {
            config.parallelTracking = false;
            return false;
        }

        check(config.parallelEntities, "the entity wave must stay enabled for this check");
        // Three ticks in a row with nothing armed and every worker parked.
        boolean isParked = this.vanadium.serverSpin().armedWindowNanos() == 0 && this.allPark();
        this.parkedTicks = isParked ? this.parkedTicks + 1 : 0;
        return this.parkedTicks >= 3;
    }

    /** A stepped tick runs normally: every pig ticks, and the wave makes it a parallel one. */
    private boolean hasStepped() {
        if (this.vanadium.serverSpin().armedWindowNanos() == Long.MAX_VALUE) {
            this.hasSteppedInParallel = true;
        }
        if (this.tickRate.isSteppingForward() || this.mobs.stream().anyMatch(mob -> this.pigTicks(mob) < 2)) {
            return false;
        }

        check(this.mobs.stream().allMatch(mob -> this.pigTicks(mob) == 2), () -> "pigs ticked "
                + this.mobs.stream().map(this::pigTicks).collect(Collectors.toSet())
                + " times over two stepped ticks");
        check(this.hasSteppedInParallel, "no stepped tick ran in parallel");
        return true;
    }

    private void restore() {
        this.tickRate.setFrozen(false);
        Vanadium.config().parallelTracking = this.originalTracking;
        if (this.rider != null) {
            this.rider.close();
        }
        for (Mob mob : this.mobs) {
            mob.discard();
        }
        this.mobs.clear();
        this.set(Objects.requireNonNull(IdleWorkers.parse(this.originalMode)));
        this.level.setChunkForced(CHUNK.x(), CHUNK.z(), false);
    }
}
