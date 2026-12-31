package com.synsenetwork.vanadium.featurebench;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics;
import com.synsenetwork.vanadium.live.FixtureProperties;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
        LiveServer.start();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                measure(server);
            } catch (Exception e) {
                throw new IllegalStateException("Feature benchmark failed", e);
            }
        });
    }

    private static void measure(MinecraftServer server) throws IOException {
        int workers = FixtureProperties.integer("vanadium.bench.workers");
        try (WorkerPool pool = new WorkerPool(workers);
             Measurements measurements = new Measurements(OUTPUT, Measurements.Settings.ofRun())) {
            TickScheduler scheduler = new TickScheduler(pool, new WaveDiagnostics(System.out::println), ISOLATION);
            Vanadium.config().enabled = true;
            writeEnvironment(workers);

            SpawnPacketBench chunkWork = new SpawnPacketBench(server.overworld(), scheduler, measurements);
            LockBench locks = new LockBench(server.overworld(), pool, measurements);
            chunkWork.spawning();
            locks.items();
            locks.neighbors();
            chunkWork.packets();
            profile(scheduler, measurements, 0);
            profile(scheduler, measurements, 2000);

            measurements.requireSelection();
            System.out.println("FEATURE_BENCH_PASSED");
            LiveServer.finish(server, "featureBench");
        }
    }

    private static void writeEnvironment(int workers) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("java=" + System.getProperty("java.runtime.version"));
        lines.add("workers=" + workers);
        lines.add("isolation=" + ISOLATION);
        lines.add("processors=" + Runtime.getRuntime().availableProcessors());
        lines.add("maxHeap=" + Runtime.getRuntime().maxMemory());
        lines.add("os=" + System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        lines.add("jvmArgs=" + ManagementFactory.getRuntimeMXBean().getInputArguments());
        lines.add("filter=" + FixtureProperties.text("vanadium.bench.filter"));
        lines.add("rounds=" + FixtureProperties.text("vanadium.bench.rounds"));
        lines.add("scale=" + FixtureProperties.text("vanadium.bench.scale"));
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            ModMetadata metadata = mod.getMetadata();
            lines.add(metadata.getId() + "=" + metadata.getVersion().getFriendlyString());
        }
        Files.writeString(OUTPUT.resolve("environment.txt"), String.join("\n", lines) + "\n");
    }

    /**
     * What it costs to watch a wave.
     *
     * @param work rounds of arithmetic in each task
     */
    private static void profile(TickScheduler scheduler, Measurements measurements, int work) throws IOException {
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
