package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import com.synsenetwork.vanadium.boundary.WorkerBoundaryChecks;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

import java.util.Objects;

/** Live checks of v3 in a world with vanilla's terrain, without clients; packaged only by {@code terrainJar}. */
public final class ServerTerrainChecks implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        LiveServer.takeTurn();
        WorkerBoundary.watch();
        if (Boolean.getBoolean("vanadium.live.jfr")) {
            LiveServer.record();
        }

        String order = System.getProperty("vanadium.terrain.order");
        if (!order.equals("off")) {
            ServerLifecycleEvents.SERVER_STARTED.register(server -> checkOrder(server, order));
            return;
        }

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            OverworldChecks overworld = new OverworldChecks(server.overworld());
            StorageChecks storage = new StorageChecks(server.overworld());
            BlendingChecks blending = new BlendingChecks(server.overworld());
            CarverChecks carvers = new CarverChecks(server.overworld());
            RingPositionChecks rings = new RingPositionChecks(server);
            StructureStartChecks starts = new StructureStartChecks(server);
            StructureReferenceChecks references = new StructureReferenceChecks(server.overworld());
            StructureLocateChecks locate = new StructureLocateChecks(server);
            DecorationChecks decoration = new DecorationChecks(server.overworld());
            NetherOreChecks netherOres = new NetherOreChecks(Objects.requireNonNull(server.getLevel(Level.NETHER)));
            TickedChecks checks = new TickedChecks(server, () -> {
                netherOres.removeTickets();
                decoration.removeTickets();
                starts.release();
                references.release();
                locate.release();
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
            netherOres.schedule(checks);
            overworld.schedule(checks);
            new StructureChecks(server).schedule(checks);
            new EndCityChecks(server).schedule(checks);
            starts.schedule(checks);
            references.schedule(checks);
            locate.schedule(checks);
            storage.schedule(checks);
            blending.schedule(checks);
            checks.start(() -> LiveServer.finish(overworld::checkSettled));
        });
    }

    /** Only this, in a world of its own: other checks would generate chunks between those of the order. */
    private static void checkOrder(MinecraftServer server, String order) {
        GenerationOrderChecks generation = new GenerationOrderChecks(server.overworld(), order);
        TickedChecks checks = new TickedChecks(server, generation::removeTickets);
        generation.schedule(checks);
        checks.start(() -> LiveServer.finish(generation::checkSettled));
    }
}
