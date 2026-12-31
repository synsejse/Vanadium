package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.LiveServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.lang.management.ManagementFactory;

/** Live Fabric regression checks; packaged only by {@code integrationChecksJar}. */
public final class ServerIntegrationChecks implements ModInitializer {
    @Override
    public void onInitialize() {
        LiveServer.start();
        TrackingPayload.register();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            // JVM start to a started server: Fabric, Minecraft and C2ME startup plus spawn preparation.
            System.out.println("LIVE_SERVER_STARTED uptimeMs=" + ManagementFactory.getRuntimeMXBean().getUptime());
            runChecks(server);
            startTickedChecks(server);
        });
    }

    /** Those that need no ticks of the server's own. */
    private static void runChecks(MinecraftServer server) {
        long start = System.nanoTime();
        ServerLevel level = server.overworld();
        run("ConfigChecks", () -> new ConfigChecks(server).run());
        run("DirtyChunkChecks", () -> new DirtyChunkChecks(level).run());
        run("CollectionReplacementChecks", () -> new CollectionReplacementChecks(level).run());
        run("ChunkLookupChecks", () -> new ChunkLookupChecks(level).run());
        run("MissingChunkChecks", () -> new MissingChunkChecks(level).run());
        run("LithiumChecks", () -> new LithiumChecks(level).run());
        run("PoiChecks", () -> new PoiChecks(level).run());
        run("FlatEntityChecks", () -> new FlatEntityChecks(level).run());
        run("SectionMoveChecks", () -> new SectionMoveChecks(level).run());
        run("TickSafetyChecks", () -> new TickSafetyChecks(level).run());
        run("NavigationChecks", () -> new NavigationChecks(level).run());
        run("PathfindingParityChecks", () -> new PathfindingParityChecks(level).run());
        run("PlayerPositionsChecks", () -> new PlayerPositionsChecks(level).run());
        run("OutboxChecks", () -> new OutboxChecks(level).run());
        run("SpawnChecks", () -> new SpawnChecks(level).run());
        run("EntitySectionChecks", () -> new EntitySectionChecks(level).run());
        run("SpawnCountChecks", () -> new SpawnCountChecks(server).run());
        run("MidTickChecks", () -> new MidTickChecks(level).run());
        run("BlockRaceChecks", () -> new BlockRaceChecks(level).run());
        run("EntityRaceChecks", () -> new EntityRaceChecks(level).run());
        run("MobRaceChecks", () -> new MobRaceChecks(level).run());
        run("LightChecks", () -> new LightChecks(level).run());
        run("ChunkPacketChecks", () -> new ChunkPacketChecks(level).run());
        run("MapFileChecks", () -> new MapFileChecks(level).run());
        // Last: its forced chunk changes tickets.
        run("EntityHotPathChecks", () -> new EntityHotPathChecks(level).run());

        System.out.println("INTEGRATION_CHECKS_PASSED");
        System.out.println("LIVE_CHECKS_DONE elapsedMs=" + (System.nanoTime() - start) / 1_000_000);
    }

    private static void run(String name, Runnable check) {
        System.out.println("LIVE_CHECK_START " + name);
        long start = System.nanoTime();
        check.run();
        System.out.println("LIVE_CHECK_DONE " + name + " elapsedMs=" + (System.nanoTime() - start) / 1_000_000);
    }

    /** Those that need real ticks. The run finishes only after they pass. */
    private static void startTickedChecks(MinecraftServer server) {
        ServerLevel level = server.overworld();
        TickedChecks ticked = new TickedChecks(server);

        // First: its downgrades should not meet the entity fixtures' waves.
        ticked.phase("PoiUnloadChecks", new PoiUnloadChecks(level)::schedule);
        ticked.phase("EntityCollectionChecks", new EntityCollectionChecks(level)::schedule);
        ticked.phase("CrowdChecks", new CrowdChecks(level)::schedule);
        ticked.phase("SpawnSkipChecks", new SpawnSkipChecks(level)::schedule);
        // Before players join: it freezes the server, then turns parallel entities and tracking off so that nothing
        // runs in parallel and no worker may spin.
        ticked.phase("IdleWorkerChecks", new IdleWorkerChecks(level)::schedule);
        ticked.phase("PlayerChecks", new PlayerChecks(level)::schedule);
        ticked.phase("TrackingChecks", new TrackingChecks(level)::schedule);
        ticked.phase("PlayerTickChecks", new PlayerTickChecks(level)::schedule);
        ticked.phase("MissingChunkChecks", new MissingChunkChecks(level)::schedule);
        ticked.phase("LoginChecks", new LoginChecks(server)::schedule);
        ticked.phase("HeldInputChecks", new HeldInputChecks(level)::schedule);
        ticked.phase("ArrivalChecks", new ArrivalChecks(level)::schedule);
        JourneyChecks journeys = new JourneyChecks(level);
        ticked.phase("JourneyChecks", journeys::schedule);
        ticked.phase("BetweenTicksChecks", new BetweenTicksChecks(level)::schedule);
        ticked.phase("AutosaveChecks", new AutosaveChecks(level)::schedule);
        ticked.phase("AsyncLocateChecks", new AsyncLocateChecks(level)::schedule);
        ticked.phase("AsyncPlayerIoChecks", new AsyncPlayerIoChecks(level)::schedule);
        ticked.phase("FrameChecks", new FrameChecks(server)::schedule);
        ticked.phase("NavigationChecks", new NavigationChecks(level)::schedule);
        ticked.phase("CarryOverChecks", new CarryOverChecks(level)::schedule);
        ticked.phase("LightChecks", new LightChecks(level)::schedule);
        ticked.phase("ReportChecks", new ReportChecks(server)::schedule);

        ticked.start(() -> {
            journeys.searchUntilStopped();
            LiveServer.finish(server, "integration", 2);
        });
    }
}
