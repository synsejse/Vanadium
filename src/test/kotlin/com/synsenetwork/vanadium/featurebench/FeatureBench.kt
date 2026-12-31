package com.synsenetwork.vanadium.featurebench

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.live.LiveServer
import com.synsenetwork.vanadium.diagnostics.TickProfile
import com.synsenetwork.vanadium.live.interactions
import com.synsenetwork.vanadium.tick.RegionGrid
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import com.synsenetwork.vanadium.tick.WorkerPool
import java.nio.file.Files
import java.nio.file.Path
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents

/** Paired feature benchmarks at server start; packaged only by featureBenchJar. */
class FeatureBench : ModInitializer {
    override fun onInitialize() {
        LiveServer.start()
        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            val workers = Integer.getInteger("vanadium.bench.workers", 4)
            try {
                WorkerPool(workers).use { pool ->
                    Measurements().use { measurements ->
                        val scheduler = TickScheduler(pool, interactions, 2, null)
                        Vanadium.config().enabled = true
                        Files.writeString(Path.of("feature-bench/environment.txt"),
                            "java=${System.getProperty("java.runtime.version")}\nworkers=$workers\nisolation=2\n" +
                                    "processors=${Runtime.getRuntime().availableProcessors()}\nmaxHeap=${Runtime.getRuntime().maxMemory()}\n" +
                                    "os=${System.getProperty("os.name")} ${System.getProperty("os.arch")}\n" +
                                    "jvmArgs=${java.lang.management.ManagementFactory.getRuntimeMXBean().inputArguments}\n" +
                                    "filter=${System.getProperty("vanadium.bench.filter", "")}\n" +
                                    "rounds=${System.getProperty("vanadium.bench.rounds", "12")}\n" +
                                    "scale=${System.getProperty("vanadium.bench.scale", "1")}\n" +
                                    net.fabricmc.loader.api.FabricLoader.getInstance().allMods.joinToString("\n") {
                                        "${it.metadata.id}=${it.metadata.version.friendlyString}"
                                    } + "\n")
                        val level = server.overworld()
                        SpawnPacketBench.spawning(scheduler, level, measurements)
                        LockBench.items(level, measurements, pool)
                        LockBench.neighbors(level, measurements)
                        SpawnPacketBench.packets(scheduler, level, measurements)
                        profile(scheduler, measurements, 0)
                        profile(scheduler, measurements, 2000)
                        measurements.requireSelection()
                        println("FEATURE_BENCH_PASSED")
                        com.synsenetwork.vanadium.live.LiveServer.finish(server, "featureBench")
                    }
                }
            } catch (e: Exception) {
                throw IllegalStateException("Feature benchmark failed", e)
            }
        }
    }

    private fun profile(scheduler: TickScheduler, measurements: Measurements, work: Int) {
        val output = LongArray(128)
        val tasks = Array(128) { index ->
            Runnable {
                var value = output[index]
                repeat(work) { value = value * 1664525 + 1013904223 }
                output[index] = value
            }
        }
        val profile = TickProfile()
        val grid = RegionGrid(Stage.BLOCK_ENTITY)
        measurements.compare("profiler-128-cells-work-$work", { on -> scheduler.setProfile(if (on) profile else null) }) {
            scheduler.begin(grid)
            tasks.forEachIndexed { i, task -> grid.enqueue(i % 16 * 2, i / 16 * 2, task) }
            scheduler.run(grid)
        }
        scheduler.setProfile(null)
        sink = output
    }

    companion object {
        @Volatile
        internal var sink: Any? = null
    }
}
