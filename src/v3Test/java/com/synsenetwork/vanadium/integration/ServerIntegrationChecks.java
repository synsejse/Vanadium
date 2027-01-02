package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import com.synsenetwork.vanadium.boundary.WorkerBoundaryChecks;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;

import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Live Fabric checks of v3; packaged only by {@code integrationJar}. */
public final class ServerIntegrationChecks implements DedicatedServerModInitializer {
    /** In the air above the floor of the flat world. */
    private static final int BLOCK_HEIGHT = 10;

    @Override
    public void onInitializeServer() {
        LiveServer.takeTurn();
        WorkerBoundary.watch();
        if (Boolean.getBoolean("vanadium.live.jfr")) {
            LiveServer.record();
        }

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            checkMods();
            placeBlock(server);
            ColumnChecks.run(server.overworld());
            TerrainCaptureChecks.run(server.overworld());
            IndependenceChecks independence = new IndependenceChecks(server);
            TickedChecks checks = new TickedChecks(server, independence::release);
            new WorkerBoundaryChecks(server).schedule(checks);
            new EmptyLoginChecks(server).schedule(checks);
            independence.schedule(checks);
            new StatusChecks(server).schedule(checks);
            new HostPauseChecks(server, independence).schedule(checks);
            new ContactChecks(server, independence).schedule(checks);
            new NavigationChecks(server, independence).schedule(checks);
            new MotionCadenceChecks(server, independence).schedule(checks);
            new PickupChecks(server, independence).schedule(checks);
            new PickupRaceChecks(server, independence).schedule(checks);
            new MergeChecks(server, independence).schedule(checks);
            new ItemMotionChecks(server, independence).schedule(checks);
            new OrbChecks(server, independence).schedule(checks);
            new FallingChecks(server).schedule(checks);
            new CombatChecks(server, independence).schedule(checks);
            new PlayerCombatChecks(server, independence).schedule(checks);
            new MenuChecks(server, independence).schedule(checks);
            new MenuNetworkChecks(server, independence).schedule(checks);
            new TradeChecks(server, independence).schedule(checks);
            ReceiptChecks receipts = new ReceiptChecks(server, independence);
            receipts.scheduleWithoutEarlyBreaks(checks, () -> new ActionChecks(server, independence).schedule(checks));
            receipts.schedule(checks);
            new FillChecks(server, independence).schedule(checks);
            new CloneChecks(server, independence).schedule(checks);
            new LocateChecks(server).schedule(checks);
            new MachineChecks(server, independence).schedule(checks);
            new HopperChainChecks(server).schedule(checks);
            new FurnaceChecks(server).schedule(checks);
            new PlayerMovementChecks(server, independence).schedule(checks);
            new TeleportChecks(server).schedule(checks);
            new LivenessChecks(server).schedule(checks);
            new ReconfigurationChecks(server).schedule(checks);
            new LoginEntityChecks(server).schedule(checks);
            new OrderedMoveChecks(server).schedule(checks);
            new PlayerFootingChecks(server).schedule(checks);
            new PortalChecks(server).schedule(checks);
            new TravellingMotionChecks(server).schedule(checks);
            new RespawnChecks(server).schedule(checks);
            new EndPortalChecks(server).schedule(checks);
            new DragonArenaChecks(server).schedule(checks);
            new GatewayChecks(server).schedule(checks);
            new GenerationChecks(server).schedule(checks);
            new NonLoadingChecks(server).schedule(checks);
            new DemandChecks(server).schedule(checks);
            new StreamingChecks(server).schedule(checks);
            new ScheduledChecks(server).schedule(checks);
            new RedstoneChecks(server).schedule(checks);
            new FluidChecks(server).schedule(checks);
            new RandomTickChecks(server).schedule(checks);
            new ProjectionChecks(server).schedule(checks);
            new ProjectionEvidenceChecks(server).schedule(checks);
            new SpatialChecks(server, independence).schedule(checks);
            new LivestockChecks(server).schedule(checks);
            new MobHostChecks(server).schedule(checks);
            new MobMaintenanceChecks(server).schedule(checks);
            new MobEligibilityChecks(server).schedule(checks);
            new VehicleChecks(server).schedule(checks);
            new BlastChecks(server, independence).schedule(checks);
            new ArrowChecks(server, independence).schedule(checks);
            new PoiChecks(server, independence).schedule(checks);
            new VillagerWalkChecks(server).schedule(checks);
            new SpawningChecks(server, independence).schedule(checks);
            new NaturalSpawnChecks(server).schedule(checks);
            new LightChecks(server).schedule(checks);
            new SkyLightChecks(server).schedule(checks);
            new PaletteChecks(server).schedule(checks);
            new SectionSnapshotChecks(server).schedule(checks);
            new SharedWordsChecks(server).schedule(checks);
            new MotionOutputChecks(server, independence).schedule(checks);
            new PlayOutputChecks(server, independence).schedule(checks);
            new InterestChecks(server, independence).schedule(checks);
            new StationaryChecks(server).schedule(checks);
            new IdleTrackingChecks(server).schedule(checks);
            new HostileChecks(server, independence).schedule(checks);
            new CreeperChecks(server, independence).schedule(checks);
            new SkeletonChecks(server, independence).schedule(checks);
            new OnlookerChecks(server).schedule(checks);
            new AdvancementReloadChecks(server).schedule(checks);
            new UserCacheChecks(server).schedule(checks);
            new SaveChecks(server).schedule(checks);
            new RemovalStateChecks(server).schedule(checks);
            new LevelFileChecks(server).schedule(checks);
            new SaveFlushChecks(server).schedule(checks);
            new SaveClientsChecks(server).schedule(checks);
            checks.start(() -> LiveServer.finish(() -> {
                checkPlacedBlock(server.overworld());
                independence.checkSettled();
            }));
        });
    }

    /** Nothing that v2 is built on may come along, nested in another mod or from the class path. */
    private static void checkMods() {
        FabricLoader loader = FabricLoader.getInstance();
        check(loader.isModLoaded("vanadium"), "Vanadium is not loaded");
        for (String mod : List.of("c2me", "lithium", "mixinsquared")) {
            check(!loader.isModLoaded(mod), mod + " is loaded");
        }
    }

    /** A player who reconnects during a generation hold needs every chunk in the login square. */
    static boolean isLoginAreaLoaded(ServerLevel level, BlockPos home) {
        return ChunkPos.rangeClosed(ChunkPos.containing(home), PrepareSpawnTask.PREPARE_CHUNK_RADIUS)
                .allMatch(pos -> level.getChunkSource().getChunkNow(pos.x(), pos.z()) != null);
    }

    /** The flat world of the fixture is there, and is changed before its first tick. */
    private static void placeBlock(MinecraftServer server) {
        check(server.isDedicatedServer(), "this is no dedicated server");
        ServerLevel level = server.overworld();
        BlockPos floor = new BlockPos(0, level.getMinY(), 0);
        check(level.getBlockState(floor).is(Blocks.BEDROCK), "the world is not the fixture's flat one");

        check(level.setBlockAndUpdate(floor.above(BLOCK_HEIGHT), Blocks.STONE.defaultBlockState()),
                "a block could not be placed");
    }

    /** The change is still there after a tick, and so is part of the save. */
    private static void checkPlacedBlock(ServerLevel level) {
        BlockPos block = new BlockPos(0, level.getMinY() + BLOCK_HEIGHT, 0);
        check(level.getBlockState(block).is(Blocks.STONE), "the placed block did not survive a tick");
    }
}
