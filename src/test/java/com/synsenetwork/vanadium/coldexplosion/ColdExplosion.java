package com.synsenetwork.vanadium.coldexplosion;

import com.synsenetwork.vanadium.live.LiveServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

/**
 * Manual cold-first-use explosion benchmark; packaged only by {@code coldExplosionJar} and run by
 * {@code runColdExplosion}.
 *
 * <p>One fresh JVM per run compares the first ordinary creeper explosion with later, warmed ones on the same path: a
 * creeper's own fuse, ticked in the flat entity wave (TNT runs serially before the wave, so it cannot reach that
 * route). Twelve identical arenas sit on a ring around one observer player in a fixed, force-loaded flat world with
 * natural spawning, weather, time and mob griefing off, so the only explosions are the fixture's. Every arena has a
 * no-AI creeper and a no-AI pig five blocks outward that the blast damages; a fenced pen of AI cows inside the ring
 * makes the entity wave large enough to use workers.
 *
 * <p>After readiness the schedule is fixed in ticks: at tick {@link ColdExplosionRun#ARM_AT} the arm acts on arena 0
 * ({@code warmup}: ignite its creeper; {@code sham}: nothing, and the creeper is discarded when the warmup blast would
 * happen; {@code load}: load and initialise {@code ServerExplosion} on the server thread with no explosion, then the
 * same discard). Measured blasts 1..N ignite arena k's creeper at {@link ColdExplosionRun#FIRST_AT} + (k - 1) ×
 * spacing; each explodes 30 ticks later. Writes {@code cold-explosion/blasts.csv}, {@code ticks.csv} (every tick from
 * setup) and a {@code cold-explosion} result JSON, then saves and stops through {@link LiveServer#finish}. A run fails
 * on any other explosion, a missing or repeated blast, or a blast before its arm says it may.
 */
public final class ColdExplosion implements ModInitializer {
    @Override
    public void onInitialize() {
        LiveServer.takeTurn();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                new ColdExplosionRun(server).start();
            } catch (Exception e) {
                throw new IllegalStateException("Cold explosion setup failed", e);
            }
        });
    }
}
