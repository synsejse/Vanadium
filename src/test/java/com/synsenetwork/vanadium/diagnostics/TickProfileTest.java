package com.synsenetwork.vanadium.diagnostics;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.tick.PreparationKind;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TickProfileTest {
    /** What the ticks' time divides into. */
    private static final List<String> SHARES = List.of("stageWaves", "preparation", "serial");

    /** The fields of a stage that has no wave to measure. */
    private static final List<String> COMMON_FIELDS = List.of("execution", "regionExecution", "callerTailWaitMs",
            "waves", "regions", "tasks", "carriedOver", "maxTasksPerRegion");

    @Test
    void timeSharesHandleEmptyCapturesAndOverlappingTimings() {
        JsonObject empty = new TickProfile().toJson().getAsJsonObject("split");
        for (String name : SHARES) {
            assertEquals(0.0, empty.get(name).getAsDouble(), name);
        }

        TickProfile profile = new TickProfile();
        profile.recordTick(100);
        profile.recordStage(Stage.ENTITY, 80);
        profile.recordPreparation(PreparationKind.SPAWN_COUNTS, 1, 30);
        JsonObject split = profile.toJson().getAsJsonObject("split");
        assertEquals(0.8, split.get("stageWaves").getAsDouble());
        assertEquals(0.3, split.get("preparation").getAsDouble());
        assertEquals(0.0, split.get("serial").getAsDouble(),
                "overlapping measurements cannot make the remainder negative");
    }

    @Test
    void stageFieldsKeepTheirNamesAndOrder() {
        TickProfile profile = new TickProfile();
        profile.recordStage(Stage.ENTITY, 1_000);
        profile.recordFlatWave(Stage.ENTITY, 40);
        profile.recordWaveCapacity(Stage.ENTITY, 1_000, 4);
        profile.recordFlatGroups(Stage.ENTITY, 8, 400, 100, 2);
        profile.recordFlatGroups(Stage.ENTITY, 6, 600, 0, 1);
        profile.recordStage(Stage.CHUNK, 2_000);
        profile.recordRegions(Stage.CHUNK, new long[]{500, 700}, 2);
        profile.recordWaveCapacity(Stage.CHUNK, 2_000, 2);
        JsonObject stages = profile.toJson().getAsJsonObject("stages");
        JsonObject entity = stages.getAsJsonObject("ENTITY");
        assertEquals(commonFieldsAnd("utilization", "avgParticipants", "groups", "longestGroup", "longestGroupStart",
                "groupsRunningAtTailStart"), List.copyOf(entity.keySet()));
        assertEquals(14, entity.get("groups").getAsInt());
        assertEquals(1.5, entity.get("groupsRunningAtTailStart").getAsDouble());
        assertEquals(0.0006, entity.getAsJsonObject("longestGroup").get("p99Ms").getAsDouble(), 1e-12);
        assertEquals(0.0001, entity.getAsJsonObject("longestGroupStart").get("p99Ms").getAsDouble(), 1e-12);
        JsonObject chunk = stages.getAsJsonObject("CHUNK");
        assertEquals(commonFieldsAnd("utilization", "avgParticipants"), List.copyOf(chunk.keySet()));
        assertEquals(0.3, chunk.get("utilization").getAsDouble(), 1e-12);
        assertEquals(COMMON_FIELDS, List.copyOf(stages.getAsJsonObject("TRACKING").keySet()));
    }

    private static List<String> commonFieldsAnd(String... others) {
        List<String> fields = new ArrayList<>(COMMON_FIELDS);
        Collections.addAll(fields, others);
        return fields;
    }

    @Test
    void percentilesUseNearestRank() {
        long[] values = LongStream.rangeClosed(1, 100).toArray();
        assertEquals(50, TickProfile.Samples.percentile(values, 50));
        assertEquals(95, TickProfile.Samples.percentile(values, 95));
        assertEquals(99, TickProfile.Samples.percentile(values, 99));
        assertEquals(7, TickProfile.Samples.percentile(new long[]{7}, 99));
    }

    @Test
    void captureCountsRegionsTasksAndWaitWithoutChangingDispatch() {
        try (WorkerPool pool = new WorkerPool(2)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 2, null);
            TickProfile profile = new TickProfile();
            AtomicInteger calls = new AtomicInteger();
            scheduler.setProfile(profile);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            scheduler.begin(grid);
            for (int chunkX : new int[]{0, 0, 4}) {
                grid.enqueue(chunkX, 0, calls::incrementAndGet);
            }
            scheduler.run(grid);
            assertEquals(3, calls.get());
            scheduler.prepare(PreparationKind.SPAWN_COUNTS, Collections.nCopies(3, calls::incrementAndGet));
            assertEquals(6, calls.get());
            // Entities: one flat wave, no regions.
            scheduler.runFlat(Stage.ENTITY, Collections.nCopies(5, () -> calls.addAndGet(100)));
            assertEquals(506, calls.get());
            calls.addAndGet(-500);

            profile.recordPhase("entities", 1_000_000);
            // Longer than any fixture wave, so the serial share is positive.
            profile.recordTick(1_000_000_000);

            JsonObject json = profile.toJson();
            assertEquals(1, json.getAsJsonObject("ticks").get("count").getAsInt());
            JsonObject blockEntities = json.getAsJsonObject("stages").getAsJsonObject("BLOCK_ENTITY");
            assertEquals(3, blockEntities.get("tasks").getAsInt());
            assertEquals(2, blockEntities.get("regions").getAsInt());
            assertEquals(1, blockEntities.get("waves").getAsInt());
            assertEquals(2, blockEntities.get("maxTasksPerRegion").getAsInt());
            assertEquals(2, blockEntities.getAsJsonObject("regionExecution").get("count").getAsInt());

            JsonObject flat = json.getAsJsonObject("stages").getAsJsonObject("ENTITY");
            assertEquals(5, flat.get("tasks").getAsInt());
            assertEquals(0, flat.get("regions").getAsInt());
            assertEquals(1, flat.get("waves").getAsInt());
            assertEquals(1, json.getAsJsonObject("phases").getAsJsonObject("entities").get("count").getAsInt());

            double utilization = blockEntities.get("utilization").getAsDouble();
            assertTrue(utilization >= 0 && utilization <= 1);
            assertEquals(3,
                    json.getAsJsonObject("preparations").getAsJsonObject("SPAWN_COUNTS").get("jobs").getAsInt());

            double shares = 0;
            for (String name : SHARES) {
                shares += json.getAsJsonObject("split").get(name).getAsDouble();
            }
            assertEquals(1.0, shares, 1e-9);

            scheduler.setProfile(null);
            scheduler.begin(grid);
            grid.enqueue(0, 0, calls::incrementAndGet);
            scheduler.run(grid);
            scheduler.prepare(PreparationKind.SPAWN_COUNTS, Collections.nCopies(2, calls::incrementAndGet));
            assertEquals(9, calls.get());
            assertEquals(json, profile.toJson());
        }
    }

    @Test
    void sampleStorageIsBoundedAndTruncationIsReported() {
        TickProfile profile = new TickProfile();
        for (int i = 0; i < TickProfile.MAX_SAMPLES + 1; i++) {
            profile.recordTick(1_000_000);
        }
        assertTrue(profile.isFull());
        JsonObject ticks = profile.toJson().getAsJsonObject("ticks");
        assertEquals(TickProfile.MAX_SAMPLES + 1, ticks.get("count").getAsInt());
        assertEquals(TickProfile.MAX_SAMPLES, ticks.get("percentileSamples").getAsInt());
    }

    @Test
    void waitCallbackRunsAfterCompletionEvenWhenATaskFails() {
        AtomicInteger finished = new AtomicInteger();
        AtomicLong waited = new AtomicLong(-1);
        List<Runnable> tasks = List.of(() -> {
            finished.incrementAndGet();
            throw new IllegalStateException("fixture");
        }, finished::incrementAndGet);
        LongConsumer callerWait = nanos -> {
            assertEquals(2, finished.get());
            waited.set(nanos);
        };
        try (WorkerPool pool = new WorkerPool(2)) {
            assertThrows(RuntimeException.class, () -> pool.runWave(tasks, callerWait, 2, null));
            assertTrue(waited.get() >= 0);
        }
    }
}
