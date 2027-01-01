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
        run("ConfigChecks.run", () -> new ConfigChecks(server).run());
        run("checkBlocks", () -> new BlockPacketChecks(level).run());
        run("checkDirty", () -> new DirtyChunkChecks(level).run());
        run("CollectionReplacementChecks.run", () -> new CollectionReplacementChecks(level).run());
        run("ChunkLookupChecks.run", () -> new ChunkLookupChecks(level).run());
        run("MissingChunkChecks.run", () -> new MissingChunkChecks(level).run());
        run("LithiumChecks.run", () -> new LithiumChecks(level).run());
        run("PoiChecks.run", () -> new PoiChecks(level).run());
        run("FlatEntityChecks.run", () -> new FlatEntityChecks(level).run());
        run("SectionMoveChecks.run", () -> new SectionMoveChecks(level).run());
        run("TickSafetyChecks.run", () -> new TickSafetyChecks(level).run());
        run("NavigationChecks.run", () -> new NavigationChecks(level).run());
        run("PathfindingParityChecks.run", () -> new PathfindingParityChecks(level).run());
        run("PlayerPositionsChecks.run", () -> new PlayerPositionsChecks(level).run());
        run("OutboxChecks.run", () -> new OutboxChecks(level).run());
        run("SpawnChecks.run", () -> new SpawnChecks(level).run());
        run("EntitySectionChecks.run", () -> new EntitySectionChecks(level).run());
        run("SpawnCountChecks.run", () -> new SpawnCountChecks(server).run());
        run("ItemChecks.run", () -> new ItemChecks(level).run());
        run("MidTickChecks.run", () -> new MidTickChecks(level).run());
        run("BlockRaceChecks.run", () -> new BlockRaceChecks(level).run());
        run("EntityRaceChecks.run", () -> new EntityRaceChecks(level).run());
        run("MobRaceChecks.run", () -> new MobRaceChecks(level).run());
        run("LightChecks.run", () -> new LightChecks(level).run());
        run("ChunkPacketChecks.run", () -> new ChunkPacketChecks(level).run());
        run("MapFileChecks.run", () -> new MapFileChecks(level).run());
        // Last: its forced chunk changes tickets.
        run("EntityHotPathChecks.run", () -> new EntityHotPathChecks(level).run());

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
        TickedChecks ticked = new TickedChecks(server, "ticked_checks");

        // First: its downgrades should not meet the entity fixtures' waves.
        ticked.phase("PoiUnloadChecks");
        new PoiUnloadChecks(level).schedule(ticked);
        ticked.phase("EntityCollectionChecks");
        new EntityCollectionChecks(level).schedule(ticked);
        ticked.phase("CrowdChecks");
        new CrowdChecks(level).schedule(ticked);
        ticked.phase("SpawnSkipChecks");
        new SpawnSkipChecks(level).schedule(ticked);
        // Before players join: it freezes the server, then turns parallel entities and tracking off so that nothing
        // runs in parallel and no worker may spin.
        ticked.phase("IdleWorkerChecks");
        new IdleWorkerChecks(level).schedule(ticked);
        ticked.phase("PlayerChecks");
        new PlayerChecks(level).schedule(ticked);
        ticked.phase("TrackingChecks");
        new TrackingChecks(level).schedule(ticked);
        ticked.phase("PlayerTickChecks");
        new PlayerTickChecks(level).schedule(ticked);
        ticked.phase("MissingChunkChecks");
        new MissingChunkChecks(level).schedule(ticked);
        ticked.phase("LoginChecks");
        new LoginChecks(server).schedule(ticked);
        ticked.phase("HeldInputChecks");
        new HeldInputChecks(level).schedule(ticked);
        ticked.phase("ArrivalChecks");
        new ArrivalChecks(level).schedule(ticked);
        ticked.phase("JourneyChecks");
        JourneyChecks journeys = new JourneyChecks(level);
        journeys.schedule(ticked);
        ticked.phase("BetweenTicksChecks");
        new BetweenTicksChecks(level).schedule(ticked);
        ticked.phase("AutosaveChecks");
        new AutosaveChecks(level).schedule(ticked);
        ticked.phase("AsyncLocateChecks");
        new AsyncLocateChecks(level).schedule(ticked);
        ticked.phase("AsyncPlayerIoChecks");
        new AsyncPlayerIoChecks(level).schedule(ticked);
        ticked.phase("FrameChecks");
        new FrameChecks(server).schedule(ticked);
        ticked.phase("NavigationChecks");
        new NavigationChecks(level).schedule(ticked);
        ticked.phase("CarryOverChecks");
        new CarryOverChecks(level).schedule(ticked);
        ticked.phase("LightChecks");
        new LightChecks(level).schedule(ticked);
        ticked.phase("ReportChecks");
        new ReportChecks(server).schedule(ticked);

        ticked.start(() -> {
            journeys.searchUntilStopped();
            LiveServer.finish(server, "integration", 2);
        });
    }
}
