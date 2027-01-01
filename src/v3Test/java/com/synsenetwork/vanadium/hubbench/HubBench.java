package com.synsenetwork.vanadium.hubbench;

import com.synsenetwork.vanadium.live.TestClient;
import net.fabricmc.api.DedicatedServerModInitializer;

/**
 * Manual benchmark of v3, packaged only by {@code hubBenchJar} and run by {@code runHubBench}: a walled square full of
 * pigs and cows, with hoppers and redstone above it. Survival players on real TCP connections ({@link TestClient})
 * walk, break grass and fight there, and up to four more may explore the Nether meanwhile. Paced at 20 TPS, as clients
 * are. With {@code hub.survival=true} {@link Survival} goes on around them.
 *
 * <p>During the measured time {@link MobStalls} holds an ordinary turn of some mob again and again, and the result says
 * what the host, the other workers and the clients got done meanwhile. {@code hub.stallMillis=0} is the control: the
 * same run without the stalls.
 *
 * <p>{@link HubBaseline} runs the same on v2 and on a server without Vanadium.
 *
 * <p>The clients share the machine and the JVM with the server; their CPU time is reported apart. Writes
 * {@code hub.json}. No figure passes or fails a run.
 */
public final class HubBench implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        HubBenchRun.launch(TurnObserver::new);
    }
}
