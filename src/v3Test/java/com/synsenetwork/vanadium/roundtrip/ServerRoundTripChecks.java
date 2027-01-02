package com.synsenetwork.vanadium.roundtrip;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

/**
 * The middle part of the round trip: v3 opens a world that the unmodified server has created. Packaged only by
 * {@code roundTripV3Jar}.
 */
public final class ServerRoundTripChecks implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        LiveServer.takeTurn();
        WorkerBoundary.watch();
        if (Boolean.getBoolean("vanadium.live.jfr")) {
            LiveServer.record();
        }

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            RoundTripChecks roundTrip = new RoundTripChecks(server);
            TickedChecks checks = new TickedChecks(server, roundTrip::release);
            roundTrip.schedule(checks);
            checks.start(() -> LiveServer.finish(roundTrip::checkChanged));
        });
    }
}
