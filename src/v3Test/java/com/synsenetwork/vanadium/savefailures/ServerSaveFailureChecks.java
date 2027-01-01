package com.synsenetwork.vanadium.savefailures;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import com.synsenetwork.vanadium.boundary.WorkerBoundaryChecks;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

/**
 * Live checks of v3 whose server stops with contents that can't be saved, and leaves a damaged file. They have a world
 * of their own, because the integration suite's is saved completely and reopened without Vanadium. Packaged only by
 * {@code saveFailuresJar}.
 */
public final class ServerSaveFailureChecks implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        LiveServer.takeTurn();
        WorkerBoundary.watch();
        if (Boolean.getBoolean("vanadium.live.jfr")) {
            LiveServer.record();
        }

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            // What the checks hold, they let go of when the server stops, also after a failure.
            TickedChecks checks = new TickedChecks(server, () -> {
            });
            new WorkerBoundaryChecks(server).schedule(checks);
            new PoiSaveChecks(server).schedule(checks);
            new UncopiedChunkChecks(server).schedule(checks);
            // The last save of the running server succeeds. Both look at what fails after it while the server stops.
            checks.start(() -> LiveServer.finish(() -> {
            }));
        });
    }
}
