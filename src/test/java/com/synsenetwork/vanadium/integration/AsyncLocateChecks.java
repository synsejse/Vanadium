package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.locate.AsyncLocate;
import com.synsenetwork.vanadium.locate.EyesOfEnder;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.dolphin.Dolphin;
import net.minecraft.world.entity.projectile.EyeOfEnder;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.item.component.MapDecorations;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.saveddata.maps.MapDecoration;
import net.minecraft.world.level.saveddata.maps.MapDecorationTypes;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.functions.ExplorationMapFunction;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Live checks for {@code asyncLocate}: {@code /locate} (structure, biome, POI), explorer maps, Eyes of Ender, and
 * dolphin treasure searches. Uses the Nether for real ungenerated-chunk structure generation (the integration overworld
 * is superflat with no structures) and the overworld for POI, biome, not-found, dolphin and Eye-of-Ender checks.
 */
final class AsyncLocateChecks {
    /** Where all searches begin. */
    private static final BlockPos ORIGIN = new BlockPos(0, 100, 0);
    private static final BlockPos POI = new BlockPos(4, 100, 4);

    /** In the middle of the dolphin's pool, near its ground. */
    private static final BlockPos POOL = new BlockPos(20, 10, 20);
    private static final ChunkPos POOL_CHUNK = ChunkPos.containing(POOL);

    /** In chunks. */
    private static final int SEARCH_RADIUS = 100;
    private static final byte ZOOM = 2;

    /** The key of a map's target in its decorations. */
    private static final String TARGET = "+";

    private static final Pattern COORDINATES = Pattern.compile("\\[-?\\d+,\\s*(?:-?\\d+|~),\\s*-?\\d+]");

    /** Keeps what a command tells whoever ran it, from whichever thread. */
    private record Listener(List<String> messages) implements CommandSource {
        @Override
        public void sendSystemMessage(Component component) {
            this.messages.add(component.getString());
        }

        @Override
        public boolean acceptsSuccess() {
            return true;
        }

        @Override
        public boolean acceptsFailure() {
            return true;
        }

        @Override
        public boolean shouldInformAdmins() {
            return false;
        }
    }

    /** What each {@code /locate} has answered so far. */
    private record Answers(List<String> poi, List<String> biome, List<String> fortress, List<String> notFound) {
        boolean isComplete() {
            return !this.poi.isEmpty() && !this.biome.isEmpty() && !this.fortress.isEmpty()
                    && !this.notFound.isEmpty();
        }
    }

    private final ServerLevel level;
    private final ServerLevel nether;
    private final MinecraftServer server;
    private final AsyncLocate asyncLocate = LiveServer.vanadium().asyncLocate();

    /** What was at {@link #POI}. */
    private BlockState previousPoi;

    /** The biome around {@link #ORIGIN}. */
    private String biome;
    private Answers answers;

    private BlockPos fortress;
    private ItemStack map = ItemStack.EMPTY;
    private ItemStack mapCopy = ItemStack.EMPTY;
    private MapId mapId;
    private ItemStack notFoundMap = ItemStack.EMPTY;

    private Dolphin dolphin;

    /** What was where the pool is. */
    private final Map<BlockPos, BlockState> previousPool = new LinkedHashMap<>();

    AsyncLocateChecks(ServerLevel level) {
        this.level = level;
        this.server = level.getServer();
        this.nether = Objects.requireNonNull(this.server.getLevel(Level.NETHER), "missing nether level");
    }

    void schedule(TickedChecks checks) {
        this.scheduleCommands(checks);
        this.scheduleMaps(checks);
        this.scheduleDolphin(checks);

        checks.then("async locate: verify dolphin cleanup and Eye of Ender", () -> {
            this.dolphin.discard();
            for (Map.Entry<BlockPos, BlockState> entry : this.previousPool.entrySet()) {
                this.level.setBlockAndUpdate(entry.getKey(), entry.getValue());
            }
            this.level.setChunkForced(POOL_CHUNK.x(), POOL_CHUNK.z(), false);
            this.checkEyes();
            System.out.println("ASYNC_LOCATE_CHECKS_PASSED");
        });
    }

    private void scheduleCommands(TickedChecks checks) {
        checks.then("async locate: dispatch /locate commands", () -> {
            check(this.asyncLocate.isEnabled(), "asyncLocate should be enabled during integration checks");
            this.level.getChunkAt(ORIGIN);
            this.previousPoi = this.level.getBlockState(POI);
            this.level.setBlockAndUpdate(POI, Blocks.BLAST_FURNACE.defaultBlockState());
            this.biome = this.level.getBiome(ORIGIN).unwrapKey().orElseThrow().identifier().toString();
            this.answers = this.locateAll();
            check(!locate(this.level, "structure minecraft:does_not_exist").isEmpty(),
                    "invalid /locate structure should fail synchronously");
        });

        checks.awaitAsync("async locate: /locate results", 150, () -> this.answers.isComplete());

        checks.then("async locate: verify /locate parity with sync", () -> {
            Answers sync = this.locateAllAtOnce();
            checkSamePlace("POI", this.answers.poi.getFirst(), sync.poi.getFirst());
            checkSamePlace("Biome", this.answers.biome.getFirst(), sync.biome.getFirst());
            checkSamePlace("Fortress", this.answers.fortress.getFirst(), sync.fortress.getFirst());
            check(this.answers.notFound.getFirst().equals(sync.notFound.getFirst()), "Not-found locate mismatch: "
                    + "async='" + this.answers.notFound.getFirst() + "' sync='" + sync.notFound.getFirst() + "'");
            this.level.setBlockAndUpdate(POI, this.previousPoi);
        });
    }

    private Answers locateAll() {
        // The Nether has real ungenerated chunks and fortresses, exercising ParallelChunkCache.getChunkForSearch.
        return new Answers(locate(this.level, "poi minecraft:armorer"), locate(this.level, "biome " + this.biome),
                locate(this.nether, "structure minecraft:fortress"),
                locate(this.level, "structure #minecraft:mineshaft"));
    }

    /** As vanilla does, on the server thread. */
    private Answers locateAllAtOnce() {
        VanadiumConfig config = Vanadium.config();
        boolean previous = config.asyncLocate;
        config.asyncLocate = false;
        try {
            return this.locateAll();
        } finally {
            config.asyncLocate = previous;
        }
    }

    /** Runs {@code /locate} at {@link #ORIGIN}. What it answers is in the list once the search is over. */
    private static List<String> locate(ServerLevel level, String what) {
        List<String> messages = new CopyOnWriteArrayList<>();
        CommandSourceStack source = new CommandSourceStack(new Listener(messages), Vec3.atCenterOf(ORIGIN), Vec2.ZERO,
                level, LevelBasedPermissionSet.OWNER, Component.literal("AsyncLocateChecks"), level.getServer());
        level.getServer().getCommands().performPrefixedCommand(source, "locate " + what);
        return messages;
    }

    private static void checkSamePlace(String what, String async, String sync) {
        check(coordinatesOf(async).equals(coordinatesOf(sync)),
                what + " locate mismatch: async='" + async + "' sync='" + sync + "'");
    }

    private static String coordinatesOf(String message) {
        Matcher matcher = COORDINATES.matcher(message);
        check(matcher.find(), "locate output missing coordinates: '" + message + "'");
        return matcher.group();
    }

    private void scheduleMaps(TickedChecks checks) {
        checks.then("async locate: dispatch explorer maps", () -> {
            HolderSet<Structure> fortresses = HolderSet.direct(this.nether.registryAccess()
                    .lookupOrThrow(Registries.STRUCTURE).getOrThrow(BuiltinStructures.FORTRESS));
            this.fortress = Objects.requireNonNull(
                    this.nether.findNearestMapStructure(fortresses, ORIGIN, SEARCH_RADIUS, false),
                    "nether should have a fortress within 100 chunks of origin");

            LootItemFunction function = ExplorationMapFunction.makeExplorationMap(fortresses)
                    .setMapDecoration(MapDecorationTypes.RED_X).setZoom(ZOOM).setSearchRadius(SEARCH_RADIUS)
                    .setSkipKnownStructures(false).build();
            this.map = lootMap(function, this.nether);
            this.mapId = Objects.requireNonNull(this.map.get(DataComponents.MAP_ID),
                    "ExplorationMapFunction must allocate MapId immediately");
            // Simulate a player looting or buying a copy before the async search resolves.
            this.mapCopy = this.map.copy();

            // Also verify not-found clears the temporary MapId on the uncopied stack.
            this.notFoundMap = lootMap(function, this.level);
            check(this.notFoundMap.has(DataComponents.MAP_ID), "temporary MapId missing before async completion");
        });

        checks.awaitAsync("async locate: explorer map completion", 120, () -> {
            MapDecorations decorations = this.map.get(DataComponents.MAP_DECORATIONS);
            return decorations != null && decorations.decorations().containsKey(TARGET)
                    && !this.notFoundMap.has(DataComponents.MAP_ID);
        });

        checks.then("async locate: verify explorer map data and copy", this::checkMap);
    }

    /** A map from a chest at {@link #ORIGIN}. */
    private static ItemStack lootMap(LootItemFunction function, ServerLevel level) {
        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(ORIGIN)).create(LootContextParamSets.CHEST);
        return function.apply(new ItemStack(Items.FILLED_MAP),
                new LootContext.Builder(params).create(Optional.empty()));
    }

    private void checkMap() {
        MapDecorations decorations = this.map.getOrDefault(DataComponents.MAP_DECORATIONS, MapDecorations.EMPTY);
        MapDecorations.Entry target = Objects.requireNonNull(decorations.decorations().get(TARGET),
                "original map stack missing '+' target decoration");
        check((int) target.x() == this.fortress.getX() && (int) target.z() == this.fortress.getZ(),
                "map decoration mismatch: got (" + target.x() + ", " + target.z() + ") expected " + this.fortress);

        check(this.mapId.equals(this.mapCopy.get(DataComponents.MAP_ID)), "copied map lost shared MapId");
        MapItemSavedData data = Objects.requireNonNull(this.nether.getMapData(this.mapId),
                () -> "MapItemSavedData missing for " + this.mapId);
        check(StreamSupport.stream(data.getDecorations().spliterator(), false).map(MapDecoration::type)
                        .anyMatch(MapDecorationTypes.RED_X::equals),
                "shared MapItemSavedData missing target decoration for pre-completion copies");
        int centerX = mapCenter(this.fortress.getX(), data.scale);
        int centerZ = mapCenter(this.fortress.getZ(), data.scale);
        check(data.centerX == centerX && data.centerZ == centerZ, "shared MapItemSavedData center mismatch: got ("
                + data.centerX + ", " + data.centerZ + ") expected (" + centerX + ", " + centerZ + ")");

        // Verify off-thread ExplorerMap.draw matches vanilla renderBiomePreviewMap byte-for-byte.
        ItemStack vanilla = new ItemStack(Items.FILLED_MAP);
        MapItem.applyNewSavedData(this.nether, vanilla, this.fortress.getX(), this.fortress.getZ(), ZOOM, true, true);
        MapItem.renderBiomePreviewMap(this.nether, vanilla);
        MapItemSavedData vanillaData = Objects.requireNonNull(MapItem.getSavedData(vanilla, this.nether));
        check(Arrays.equals(data.colors, vanillaData.colors),
                "off-thread biome preview colors differ from vanilla MapItem.renderBiomePreviewMap");
    }

    /** Of the map that covers the block, along one axis. The maps' grid begins half a map before the zero point. */
    private static int mapCenter(int block, byte scale) {
        int width = MapItem.IMAGE_WIDTH * (1 << scale);
        int offset = MapItem.IMAGE_WIDTH / 2;
        return Math.floorDiv(block + offset, width) * width + width / 2 - offset;
    }

    private void scheduleDolphin(TickedChecks checks) {
        checks.then("async locate: force dolphin chunk", () -> {
            this.level.resetEmptyTime();
            this.level.setChunkForced(POOL_CHUNK.x(), POOL_CHUNK.z(), true);
            this.level.getChunk(POOL_CHUNK.x(), POOL_CHUNK.z());
        });

        checks.awaitAsync("async locate: dolphin chunk entity-ticking", 100, () ->
                this.level.isPositionEntityTicking(POOL));

        checks.then("async locate: dispatch dolphin treasure search", () -> {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dy = -1; dy <= 3; dy++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        BlockPos pos = POOL.offset(dx, dy, dz);
                        this.previousPool.put(pos, this.level.getBlockState(pos));
                        this.level.setBlockAndUpdate(pos, poolBlock(dx, dy, dz).defaultBlockState());
                    }
                }
            }
            this.dolphin = Objects.requireNonNull(
                    EntityTypes.DOLPHIN.create(this.level, EntitySpawnReason.COMMAND), "failed to create dolphin");
            this.dolphin.setPos(Vec3.atCenterOf(POOL));
            this.dolphin.setGotFish(true);
            this.dolphin.setAirSupply(this.dolphin.getMaxAirSupply());
            this.level.addFreshEntity(this.dolphin);
        });

        // Superflat overworld has no dolphin structures, so the async locate resolves null -> stuck -> gotFish=false.
        checks.awaitAsync("async locate: dolphin treasure completion", 120, () ->
                !this.dolphin.gotFish() && this.asyncLocate.inFlight() == 0);
    }

    /** Relative to {@link #POOL}. */
    private static Block poolBlock(int dx, int dy, int dz) {
        if (dy == -1 || Math.abs(dx) == 2 || Math.abs(dz) == 2) {
            return Blocks.STONE;
        }

        return dy <= 1 ? Blocks.WATER : Blocks.AIR;
    }

    private void checkEyes() {
        GameProfile profile = new GameProfile(UUID.randomUUID(), "AsyncLocateEye");
        ServerPlayer player = new ServerPlayer(this.server, this.level, profile, ClientInformation.createDefault());
        player.connection = new ServerGamePacketListenerImpl(this.server, new Connection(PacketFlow.SERVERBOUND),
                player, CommonListenerCookie.createInitial(profile, false)) {
            @Override
            public void send(Packet<?> packet) {
            }
        };
        player.setPos(Vec3.atBottomCenterOf(ORIGIN));
        ItemStack eyes = new ItemStack(Items.ENDER_EYE, 2);
        player.setItemInHand(InteractionHand.MAIN_HAND, eyes);
        // Flat overworld has no stronghold placements: must return CONSUME immediately without consuming an eye.
        check(!EyesOfEnder.canFindAnything(this.level), "flat overworld should report no stronghold placements");
        InteractionResult result = Items.ENDER_EYE.use(this.level, player, InteractionHand.MAIN_HAND);
        check(result.equals(InteractionResult.CONSUME),
                "expected CONSUME with no stronghold placements, got " + result);
        check(eyes.getCount() == 2, "eye should not be consumed when no stronghold placements exist");

        // Also verify the async launch helper spawns EyeOfEnder and consumes one eye cleanly.
        EyesOfEnder.launch(this.level, player, eyes, new BlockPos(200, 64, 200));
        List<EyeOfEnder> launched = this.level.getEntitiesOfClass(EyeOfEnder.class, new AABB(ORIGIN).inflate(32));
        check(!launched.isEmpty() && eyes.getCount() == 1,
                "EyesOfEnder.launch did not spawn eye and consume 1 stack item");
        for (EyeOfEnder eye : launched) {
            eye.discard();
        }
    }
}
