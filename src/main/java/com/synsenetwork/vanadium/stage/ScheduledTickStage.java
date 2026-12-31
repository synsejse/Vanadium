package com.synsenetwork.vanadium.stage;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TaskPace;
import com.synsenetwork.vanadium.tick.TickAttempt;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The SCHEDULED_TICK stage: every level's due block ticks as one wave, then their due fluid ticks as another
 * ({@code ServerLevel.tick}'s two {@code LevelTicks.tick} calls).
 *
 * <p>Due ticks are collected under the {@code LevelTicks} monitor on the server thread and run after it is released,
 * using reusable {@link Task}s so steady waves allocate no per-tick closures. Each task claims its tick lock-free in
 * {@code LevelTicksMixin} ({@code clearArea} may cancel it meanwhile), and pending and executed ticks stay visible to
 * {@code willTickThisTick}/{@code copyArea} until the wave finishes, as during vanilla's drain.
 *
 * <p>Command blocks reach any place and any player, so they run after the wave, on the server thread and in vanilla's
 * order.
 */
public final class ScheduledTickStage {
    /** Vanilla's limit per level and kind. The rest stays queued, in its order. */
    private static final int MAX_TICKS = 65_536;

    /** Run in every level however little time there is. */
    private static final int LEAST_TICKS = 500;

    /** One level's ticks of one kind, and what runs those due at {@code time}. */
    public record Source<T>(ServerLevel level, LevelTicks<T> ticks, long time, BiConsumer<BlockPos, T> ticker) {
        /** {@code LevelTicksMixin} adds the interface to the class after compilation, with the same type parameter. */
        @SuppressWarnings("unchecked")
        private ScheduledTickAccess<T> access() {
            return (ScheduledTickAccess<T>) this.ticks;
        }
    }

    /** Runs one due tick. */
    private static final class Task implements Runnable {
        /** Kept as an object: a reference made per tick would allocate. */
        private static final Consumer<Task> TICK = Task::tick;

        /** Null while the task is not in use, as {@link #tick}. */
        private @Nullable Source<Object> source;
        private @Nullable ScheduledTick<Object> tick;

        /** The tick's place among those collected from its source. */
        private int index;

        @SuppressWarnings("unchecked")
        private <T> void set(Source<T> source, ScheduledTick<T> tick, int index) {
            this.source = (Source<Object>) source;
            this.tick = (ScheduledTick<Object>) tick;
            this.index = index;
        }

        private void clear() {
            this.source = null;
            this.tick = null;
        }

        @Override
        public void run() {
            Source<Object> source = Objects.requireNonNull(this.source);
            ScheduledTick<Object> tick = Objects.requireNonNull(this.tick);
            if (!source.access().vanadium$claim(this.index)) {
                return;
            }

            try {
                if (tick.type() instanceof CommandBlock) {
                    // It waits for the chunks it needs: a chain that started over would run its first commands twice.
                    TickAttempt.waiting(this::tick);
                } else if (!TickAttempt.tick(TICK, this)) {
                    source.ticks().schedule(new ScheduledTick<>(
                            tick.type(), tick.pos(), source.time() + 1, tick.priority(), tick.subTickOrder()));
                }
            } catch (Throwable failure) {
                throw LevelCrash.of(source.level(), failure);
            }
        }

        private void tick() {
            Source<Object> source = Objects.requireNonNull(this.source);
            ScheduledTick<Object> tick = Objects.requireNonNull(this.tick);
            source.ticker().accept(tick.pos(), tick.type());
        }
    }

    private final TickScheduler scheduler;
    private final RegionGrid grid = new RegionGrid(Stage.SCHEDULED_TICK);
    private final TaskPace blockPace = new TaskPace(LEAST_TICKS);
    private final TaskPace fluidPace = new TaskPace(LEAST_TICKS);

    /** Reused from wave to wave; the running one uses the first {@link #used}. */
    private final List<Task> tasks = new ArrayList<>();
    private int used;

    /** The tasks of command blocks. */
    private final List<Task> commands = new ArrayList<>();

    public ScheduledTickStage(TickScheduler scheduler) {
        this.scheduler = scheduler;
    }

    /**
     * Runs due block ticks for about {@code nanos}, {@link Long#MAX_VALUE} for all of them. The first of {@code levels}
     * has the most time.
     */
    void runBlocks(List<ServerLevel> levels, long nanos) {
        List<Source<Block>> sources = new ArrayList<>();
        for (ServerLevel level : levels) {
            if (!level.isDebug()) {
                sources.add(new Source<>(level, level.getBlockTicks(), level.getGameTime(), level::tickBlock));
            }
        }
        this.runDue(sources, this.blockPace, nanos);
    }

    void runFluids(List<ServerLevel> levels, long nanos) {
        List<Source<Fluid>> sources = new ArrayList<>();
        for (ServerLevel level : levels) {
            if (!level.isDebug()) {
                sources.add(new Source<>(level, level.getFluidTicks(), level.getGameTime(), level::tickFluid));
            }
        }
        this.runDue(sources, this.fluidPace, nanos);
    }

    /** One kind's ticks. Public for the live checks, which bring lists of their own. */
    public <T> void runDue(List<Source<T>> sources, TaskPace pace, long nanos) {
        if (!Vanadium.config().parallelScheduledTicks) {
            for (Source<T> source : sources) {
                source.ticks().tick(source.time(), MAX_TICKS, source.ticker());
            }
            return;
        }

        long began = System.nanoTime();
        int room = pace.fit(nanos);
        this.scheduler.begin(this.grid);
        try {
            for (Source<T> source : sources) {
                this.collect(source, Math.clamp(room - this.used, LEAST_TICKS, MAX_TICKS));
            }
            this.scheduler.run(this.grid);

            for (Task task : this.commands) {
                task.run();
            }
            pace.ran(this.used, System.nanoTime() - began);
        } finally {
            this.commands.clear();
            for (int i = 0; i < this.used; i++) {
                this.tasks.get(i).clear();
            }
            this.used = 0;
            for (Source<T> source : sources) {
                source.access().vanadium$finish();
            }
        }
    }

    /** Queues up to {@code limit} of the ticks that are due. */
    private <T> void collect(Source<T> source, int limit) {
        this.grid.selectWorld(source.level().dimension().identifier().toString());
        List<ScheduledTick<T>> due = source.access().vanadium$collect(source.time(), limit);
        for (int index = 0; index < due.size(); index++) {
            if (this.used == this.tasks.size()) {
                this.tasks.add(new Task());
            }
            Task task = this.tasks.get(this.used++);
            ScheduledTick<T> tick = due.get(index);
            task.set(source, tick, index);
            if (tick.type() instanceof CommandBlock) {
                this.commands.add(task);
            } else {
                this.grid.enqueue(tick.pos().getX() >> 4, tick.pos().getZ() >> 4, task);
            }
        }

        TickProfile profile = this.scheduler.profile();
        if (profile != null && due.size() == limit) {
            profile.recordCarriedOver(Stage.SCHEDULED_TICK, source.access().vanadium$countDue(source.time()));
        }
    }
}
