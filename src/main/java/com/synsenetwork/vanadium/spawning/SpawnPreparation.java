package com.synsenetwork.vanadium.spawning;

import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.synsenetwork.vanadium.compat.C2MEFilter;
import com.synsenetwork.vanadium.entity.ColumnScan;
import com.synsenetwork.vanadium.tick.PreparationKind;
import com.synsenetwork.vanadium.tick.TickScheduler;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Counts a level's mobs for natural spawning in slices, one per worker, and adds them up before any mob spawns.
 * Vanilla's {@code NaturalSpawner.createState} does the counting: {@code NaturalSpawnerMixin} gives it a slice in place
 * of the level's entities ({@link #entitiesForCount}).
 */
public final class SpawnPreparation {
    private static final int MIN_PARALLEL_ENTITIES = 1024;
    private static final int TARGET_ENTITIES_PER_JOB = 256;

    /** What visiting one chunk column of the section index costs, in entities (a few cache misses either way). */
    private static final int COLUMN_COST = 2;

    /** Set while this thread's {@code createState} only tells what it would count. */
    private static final ThreadLocal<@Nullable Source> SOURCE = new ThreadLocal<>();

    /** What this thread's {@code createState} counts. */
    private static final ThreadLocal<@Nullable Iterable<Entity>> SLICE = new ThreadLocal<>();

    /** Whose players the calculator shares that this thread is making. */
    private static final ThreadLocal<@Nullable LocalMobCapCalculator> SHARED_CAPS = new ThreadLocal<>();

    /** What {@code createState} would count. */
    private static final class Source {
        private @Nullable Iterable<Entity> entities;
    }

    private SpawnPreparation() {
    }

    /** The entities that {@code createState} counts on this thread, instead of the {@code original} ones. */
    public static Iterable<Entity> entitiesForCount(Iterable<Entity> original) {
        Source source = SOURCE.get();
        if (source != null) {
            source.entities = original;
            return List.of();
        }

        Iterable<Entity> slice = SLICE.get();
        return slice == null ? original : slice;
    }

    /** A new calculator on this thread shares the players near each chunk with this one, if it is not null. */
    public static @Nullable LocalMobCapCalculator sharedCaps() {
        return SHARED_CAPS.get();
    }

    /** Replaces {@code createState} with parallel spawning on: the level's entities, counted in slices. */
    public static NaturalSpawner.SpawnState count(TickScheduler scheduler, int chunkCount, ServerLevel level,
                                                  NaturalSpawner.ChunkGetter chunks, LocalMobCapCalculator localCaps) {
        Iterable<Entity> entities = capture(chunkCount, level, chunks, localCaps);
        return count(scheduler, chunkCount, level, entities, chunks, localCaps, () -> {
            SHARED_CAPS.set(localCaps);
            try {
                return new LocalMobCapCalculator(level.getChunkSource().chunkMap);
            } finally {
                SHARED_CAPS.remove();
            }
        });
    }

    /**
     * The entities {@code createState} would count, after other mods' wrappers (notably Lithium's section iteration and
     * C2ME's simulated-chunk filter). This empty pass creates only an empty state and reads no entity: both wrappers
     * are lazy, and per-entity work stays in the workers' slices.
     */
    public static Iterable<Entity> capture(int chunkCount, ServerLevel level, NaturalSpawner.ChunkGetter chunks,
                                           LocalMobCapCalculator localCaps) {
        Source source = new Source();
        SOURCE.set(source);
        try {
            NaturalSpawner.createState(chunkCount, level, chunks, localCaps);
        } finally {
            SOURCE.remove();
        }

        if (source.entities == null) {
            throw new IllegalStateException("createState did not ask for the level's entities");
        }
        return source.entities;
    }

    /**
     * Counts {@code entities}, in parallel slices once there are enough. Public for live checks and benchmarks, which
     * count their own.
     *
     * @param jobCaps makes the empty calculator that each parallel job begins with
     */
    public static NaturalSpawner.SpawnState count(TickScheduler scheduler, int chunkCount, ServerLevel level,
                                                  Iterable<Entity> entities, NaturalSpawner.ChunkGetter chunks,
                                                  LocalMobCapCalculator localCaps,
                                                  Supplier<LocalMobCapCalculator> jobCaps) {
        List<Iterable<Entity>> slices = slice(entities, scheduler.workerCount() + 1);
        if (slices.size() == 1) {
            return createState(chunkCount, level, slices.getFirst(), chunks, localCaps);
        }

        NaturalSpawner.SpawnState[] states = new NaturalSpawner.SpawnState[slices.size()];
        List<Runnable> jobs = new ArrayList<>(states.length);
        for (int i = 0; i < states.length; i++) {
            int job = i;
            jobs.add(() -> states[job] = createState(chunkCount, level, slices.get(job), chunks, jobCaps.get()));
        }
        scheduler.prepare(PreparationKind.SPAWN_COUNTS, jobs);

        // In the order of the entities, and with them their charges: it decides how a sum of doubles is rounded.
        for (int i = 1; i < states.length; i++) {
            merge(states[0], states[i]);
        }
        return states[0];
    }

    /** Consecutive slices of {@code entities} that cost about the same, one while there are few. At least one. */
    private static List<Iterable<Entity>> slice(Iterable<Entity> entities, int maxSlices) {
        // C2ME restricts counting to simulated chunks through an unsized filtering wrapper; unwrap it so the per-entity
        // chunk lookup runs inside the parallel slices instead of a serial copy.
        C2MEFilter wrapper = C2MEFilter.of(entities);
        Iterable<Entity> source = wrapper == null ? entities : wrapper.entities();
        Predicate<Entity> filter = wrapper == null ? null : wrapper.predicate();

        if (source instanceof ColumnScan<Entity> columns) {
            return sliceColumns(columns, filter, maxSlices);
        }
        if (source instanceof Collection<Entity> sized && sized.size() < MIN_PARALLEL_ENTITIES) {
            return List.of(filtered(source, filter));
        }

        // Unsized, possibly single-pass iterables from other mods are copied once.
        List<Entity> snapshot = Lists.newArrayList(source);
        int size = snapshot.size();
        if (size < MIN_PARALLEL_ENTITIES) {
            return List.of(filtered(snapshot, filter));
        }

        List<Iterable<Entity>> slices = new ArrayList<>();
        int length = Math.ceilDiv(size, sliceCount(size, maxSlices));
        for (int from = 0; from < size; from += length) {
            slices.add(filtered(snapshot.subList(from, Math.min(size, from + length)), filter));
        }
        return slices;
    }

    /**
     * Lithium's section iteration: splits the index's column slots, weighted by what the previous count saw in each,
     * without reading any column here. The jobs walk their columns themselves.
     */
    private static List<Iterable<Entity>> sliceColumns(ColumnScan<Entity> columns, @Nullable Predicate<Entity> filter,
                                                       int maxSlices) {
        long cost = columns.weight() + (long) columns.size() * COLUMN_COST;
        int count = cost < MIN_PARALLEL_ENTITIES ? 1 : sliceCount(cost, maxSlices);
        int[] bounds = columns.split(count, COLUMN_COST);
        List<Iterable<Entity>> slices = new ArrayList<>(bounds.length - 1);
        for (int i = 1; i < bounds.length; i++) {
            slices.add(columns.range(bounds[i - 1], bounds[i], filter));
        }
        return slices;
    }

    private static int sliceCount(long entities, int maxSlices) {
        return (int) Math.min(maxSlices, Math.ceilDiv(entities, TARGET_ENTITIES_PER_JOB));
    }

    private static Iterable<Entity> filtered(Iterable<Entity> entities, @Nullable Predicate<Entity> filter) {
        return filter == null ? entities : Iterables.filter(entities, filter::test);
    }

    /** Vanilla's {@code createState}, of {@code entities} instead of all in the level. */
    public static NaturalSpawner.SpawnState createState(int chunkCount, ServerLevel level, Iterable<Entity> entities,
                                                        NaturalSpawner.ChunkGetter chunks,
                                                        LocalMobCapCalculator localCaps) {
        SLICE.set(entities);
        try {
            return NaturalSpawner.createState(chunkCount, level, chunks, localCaps);
        } finally {
            SLICE.remove();
        }
    }

    /** Adds what {@code state} counted to {@code result}. Public for live checks. */
    public static void merge(NaturalSpawner.SpawnState result, NaturalSpawner.SpawnState state) {
        for (Object2IntMap.Entry<MobCategory> entry : state.mobCategoryCounts.object2IntEntrySet()) {
            result.mobCategoryCounts.addTo(entry.getKey(), entry.getIntValue());
        }
        ((SpawnStateAccess) result).vanadium$syncCategoryCounts();
        result.spawnPotential.charges.addAll(state.spawnPotential.charges);

        LocalMobCapCalculator target = result.localMobCapCalculator;
        LocalMobCapCalculator source = state.localMobCapCalculator;
        if (target.playersNearChunk != source.playersNearChunk) {
            target.playersNearChunk.putAll(source.playersNearChunk);
        }
        source.playerMobCounts.forEach((player, counts) -> {
            LocalMobCapCalculator.MobCounts existing = target.playerMobCounts.putIfAbsent(player, counts);
            if (existing == null) {
                return;
            }

            IntBinaryOperator sum = Integer::sum;
            for (Object2IntMap.Entry<MobCategory> entry : counts.counts.object2IntEntrySet()) {
                existing.counts.mergeInt(entry.getKey(), entry.getIntValue(), sum);
            }
        });
        ((LocalMobCapAccess) target).vanadium$syncSnapshotCounts();
    }
}
