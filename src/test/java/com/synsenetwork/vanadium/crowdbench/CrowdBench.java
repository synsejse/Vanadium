package com.synsenetwork.vanadium.crowdbench;

import com.synsenetwork.vanadium.live.BotClient;
import com.synsenetwork.vanadium.live.LiveServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Manual crowd benchmark, packaged only by {@code crowdBenchJar} and run by {@code runCrowdBench}: many players and
 * many mobs in one small fenced area at night. The players are {@link BotClient}s on real TCP connections, so login,
 * packet decoding, packet encoding, compression and the network threads are part of the measured server. Paced at 20
 * TPS, as clients are.
 *
 * <p>Besides tick time and CPU by thread role it reports what a client sees: the gaps between updates and the time
 * until a block action is acknowledged. The bots share the machine and the JVM; their CPU is reported apart
 * ({@code client_cpu_ms}).
 *
 * <p>{@code crowd.stutters} then has things happen that make servers stutter ({@link Stutters}); they are part of the
 * result.
 *
 * <p>With {@code crowd.compare} every other window changes some live options, in the order A B B A, and
 * {@link Comparison} says what that made of each figure. Windows follow {@link CrowdBenchRun#SETTLING_TICKS} after a
 * change, and the warm-up has run both ways.
 *
 * <p>Writes {@code crowd-bench/windows.csv}, {@code threads.csv}, {@code packets.csv} (what the clients received over
 * all windows, by type) and a {@code crowd-bench} result, then stops through {@link LiveServer#finish}.
 */
public final class CrowdBench implements ModInitializer {
    @Override
    public void onInitialize() {
        LiveServer.takeTurn();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                new CrowdBenchRun(server).start();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }
}
