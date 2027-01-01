package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import com.synsenetwork.vanadium.boundary.WorkerBoundaryChecks;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

/** Live checks of v3 in a world with vanilla's terrain, without clients; packaged only by {@code terrainJar}. */
public final class ServerTerrainChecks implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        LiveServer.takeTurn();
        WorkerBoundary.watch();
        if (Boolean.getBoolean("vanadium.live.jfr")) {
            LiveServer.record();
        }

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            OverworldChecks overworld = new OverworldChecks(server.overworld());
            StorageChecks storage = new StorageChecks(server.overworld());
            BlendingChecks blending = new BlendingChecks(server.overworld());
            CarverChecks carvers = new CarverChecks(server.overworld());
            RingPositionChecks rings = new RingPositionChecks(server);
            StructureStartChecks starts = new StructureStartChecks(server);
            DecorationChecks decoration = new DecorationChecks(server.overworld());
            TickedChecks checks = new TickedChecks(server, () -> {
                decoration.removeTickets();
                starts.release();
                rings.release();
                carvers.removeTickets();
                blending.release();
                storage.release();
                overworld.removeTickets();
            });
            new WorkerBoundaryChecks(server).schedule(checks);
            new TerrainWriteChecks(server).schedule(checks);
            carvers.schedule(checks);
            rings.schedule(checks);
            decoration.schedule(checks);
            overworld.schedule(checks);
            new StructureChecks(server).schedule(checks);
            new EndCityChecks(server).schedule(checks);
            starts.schedule(checks);
            storage.schedule(checks);
            blending.schedule(checks);
            checks.start(() -> LiveServer.finish(overworld::checkSettled));
        });
    }
}
