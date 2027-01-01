package com.synsenetwork.vanadium.featurebench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.diagnostics.WaveWatchdog;
import com.synsenetwork.vanadium.live.FixtureProperties;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.fabricmc.api.ModInitializer;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Paired feature benchmarks at server start; packaged only by {@code featureBenchJar}. */
public final class FeatureBench implements ModInitializer {
    private static final Path OUTPUT = Path.of("feature-bench");

    /** In chunks. */
    private static final int ISOLATION = 2;

    /** Regions that the profiler watches, 16 in a row, one task each. */
    private static final int CELLS = 128;

    @Override
    public void onInitialize() {
        LiveServer.run(FeatureBench::measure);
    }

    private static void measure(MinecraftServer server) throws IOException {
        int workers = FixtureProperties.integer("vanadium.bench.workers");
        try (WorkerPool pool = new WorkerPool(workers);
             PairedMeasurements measurements = new PairedMeasurements(OUTPUT, PairedMeasurements.Settings.ofRun())) {
            TickScheduler scheduler = new TickScheduler(pool, new WaveWatchdog(System.out::println), ISOLATION);
            Vanadium.config().enabled = true;

            SpawnPacketBench chunkWork = new SpawnPacketBench(server.overworld(), scheduler, measurements);
            ItemMergeBench itemMerges = new ItemMergeBench(server.overworld(), pool, measurements);
            chunkWork.spawning();
            itemMerges.items();
            chunkWork.packets();
            profile(scheduler, measurements, 0);
            profile(scheduler, measurements, 2000);

            measurements.requireSelection();
            publish(server, workers);
            System.out.println("FEATURE_BENCH_PASSED");
            LiveServer.finish(server, "featureBench");
        }
    }

    /** What the samples were taken with. */
    private static void publish(MinecraftServer server, int workers) {
        JsonObject result = new JsonObject();
        result.addProperty("workers", workers);
        result.addProperty("isolation", ISOLATION);
        for (String name : List.of("filter", "rounds", "scale")) {
            result.addProperty(name, FixtureProperties.text("vanadium.bench." + name));
        }
        LiveServer.publish(server, "feature-bench", result);
    }

    /**
     * What it costs to watch a wave.
     *
     * @param work rounds of arithmetic in each task
     */
    private static void profile(TickScheduler scheduler, PairedMeasurements measurements, int work) throws IOException {
        long[] output = new long[CELLS];
        Runnable[] tasks = new Runnable[CELLS];
        for (int i = 0; i < CELLS; i++) {
            int cell = i;
            tasks[i] = () -> {
                long value = output[cell];
                for (int round = 0; round < work; round++) {
                    value = value * 1664525 + 1013904223;
                }
                output[cell] = value;
            };
        }

        TickProfile profile = new TickProfile();
        RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
        String name = "profiler-" + CELLS + "-cells-work-" + work;
        measurements.compare(name, on -> scheduler.setProfile(on ? profile : null), () -> {
            scheduler.begin(grid);
            for (int i = 0; i < CELLS; i++) {
                grid.enqueue(i % 16 * 2, i / 16 * 2, tasks[i]);
            }
            scheduler.run(grid);
        });
        scheduler.setProfile(null);
        measurements.keep(output);
    }
}
