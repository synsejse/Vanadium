package com.synsenetwork.vanadium.mixedbench;

import com.synsenetwork.vanadium.live.LiveServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

/**
 * Manual realistic whole-server benchmark; packaged only by {@code mixedBenchJar} and run by {@code runMixedBench}.
 *
 * <p>Setup builds player bases on generated terrain, joins real players over a mocked transport and waits (at 20 TPS)
 * until chunk loading around them settles. Warmup and the measured windows then run a fixed number of ticks each, paced
 * at 20 TPS unless {@code mixed.sprint} is set, from the same time of day and weather, so enabled and serial runs
 * advance the world equally. Writes {@code mixed-bench/windows.csv}, {@code threads.csv}, {@code entities.csv} and a
 * {@code mixed-bench} result JSON, then saves and stops through {@link LiveServer#finish}.
 *
 * <p>Every tick from the end of setup to the last measured tick is kept in {@code ticks.csv} (ID, {@code tickServer}
 * duration and completion on the JVM-uptime clock of {@code -Xlog} decorations), buffered and written at each boundary;
 * {@code boundaries.csv} marks setup, readiness, the JFR start and every window edge on the same clock.
 *
 * <p>Output errors throw. If the server stops before the last window (a crash, including this fixture's, or a shutdown
 * request), the run writes the pending ticks and stops JFR into {@code live.jfr}, best effort, and never marks a pass.
 */
public final class MixedBench implements ModInitializer {
    @Override
    public void onInitialize() {
        LiveServer.takeTurn();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                new MixedBenchRun(server).start();
            } catch (Exception e) {
                throw new IllegalStateException("Mixed benchmark setup failed", e);
            }
        });
    }
}
