package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import com.synsenetwork.vanadium.live.TestPlayer;
import com.synsenetwork.vanadium.spawning.LocalMobCapAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Real player membership, connection ticks, chunk delivery, tracking and block edits across real ticks. */
final class PlayerChecks {
    /** The pig, the edited block and the second player are in (16, 8); the first player walks into (17, 8). */
    private static final List<ChunkPos> CHUNKS = List.of(new ChunkPos(16, 8), new ChunkPos(17, 8));

    /** Where the first player joins, next to the boundary between the two chunks. */
    private static final BlockPos SPOT = CHUNKS.getFirst().getBlockAt(15, 100, 8);

    /** The block that is broken. */
    private static final BlockPos EDIT = SPOT.south();

    private static final double START_X = SPOT.getX() + 0.5;
    private static final int MOVES = 4;
    private static final double MOVE_BLOCKS = 0.5;

    /** Chunks around the first player in which mobs are counted: past the spawn distance on every side. */
    private static final int COUNTED_RADIUS = 10;

    /** So many that about 90 of each category are near a player, more than any cap. */
    private static final int COUNTED_MOBS = 1600;

    private final ServerLevel level;
    private final MinecraftServer server;
    private TestPlayer first;
    private TestPlayer second;
    private Pig pig;

    /** The first player's tick when they joined. */
    private int joinTick;
    private int moved;

    PlayerChecks(ServerLevel level) {
        this.level = level;
        this.server = level.getServer();
    }

    void schedule(TickedChecks checks) {
        this.scheduleJoining(checks);
        this.scheduleMoving(checks);
        this.scheduleEditing(checks);
        this.scheduleLeaving(checks);
    }

    private void scheduleJoining(TickedChecks checks) {
        checks.then("two players join through PlayerList", () -> {
            // The live world is empty; give the players and pig a small, stable floor across the boundary.
            for (int dx = -5; dx <= 5; dx++) {
                for (int dz = -3; dz <= 4; dz++) {
                    this.level.setBlockAndUpdate(SPOT.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
                }
            }

            this.first = TestPlayer.joinRecording(this.level, "LivePlayerA", Vec3.atBottomCenterOf(SPOT));
            this.second = TestPlayer.joinRecording(this.level, "LivePlayerB", Vec3.atBottomCenterOf(SPOT.west(3)));
            for (TestPlayer test : List.of(this.first, this.second)) {
                ServerPlayer player = test.player();
                player.setGameMode(GameType.CREATIVE);
                check(this.server.getPlayerList().getPlayer(player.getUUID()) == player,
                        player + " is not in the player list");
                check(this.level.players().contains(player), player + " is not in the level");
            }

            this.pig = Objects.requireNonNull(EntityTypes.PIG.create(this.level, EntitySpawnReason.COMMAND));
            this.pig.setPos(Vec3.atBottomCenterOf(SPOT.offset(-2, 0, 2)));
            this.pig.setNoAi(true);
            this.pig.setPersistenceRequired();
            check(this.level.addFreshEntity(this.pig), "the pig was not added");
            this.joinTick = this.first.player().tickCount;
        });

        checks.awaitAsync("both clients settle their fixture chunks, each other and the tracked pig", 150, () ->
                this.hasSettled(this.first, this.second) && this.hasSettled(this.second, this.first));

        // Their clients answered where the server placed them before their first tick, which is no move.
        checks.then("neither was put back while they joined", () -> {
            for (TestPlayer test : List.of(this.first, this.second)) {
                check(test.placements() == 1, "the server placed " + test.player().getGameProfile().name() + " "
                        + test.placements() + " times");
            }
        });
    }

    private boolean hasSettled(TestPlayer test, TestPlayer other) {
        return test.player().connection.hasClientLoaded()
                && CHUNKS.stream().allMatch(chunk -> this.isSettled(test, chunk))
                && isPairedWith(test, other.player()) && isPairedWith(test, this.pig);
    }

    /**
     * The floor loads the fixture chunks before the players join, so vanilla tracking sends them at once (C2ME's
     * no-tick view distance sends FULL chunks). C2ME's ServerAccessibleChunkSending status, reached a few ticks later
     * on the way to BLOCK_TICKING, sends each chunk again through {@code ChunkMap.onChunkReadyToSend}. Until the
     * re-send goes out, the chunk is pending for the player, so {@code isChunkTracked} is false: vanilla withholds its
     * block updates and unpairs its entities from that player, and a block break or discard in that window is
     * legitimately never sent as a packet. A ticking chunk has passed that status; it is settled once neither player
     * has it pending.
     */
    private boolean isSettled(TestPlayer test, ChunkPos chunk) {
        ServerChunkCache chunks = this.level.getChunkSource();
        ChunkHolder holder = chunks.getVisibleChunkIfPresent(chunk.pack());
        return holder != null && holder.getTickingChunk() != null
                && chunks.chunkMap.isChunkTracked(test.player(), chunk.x(), chunk.z())
                && test.packets().stream().anyMatch(packet ->
                        packet instanceof ClientboundLevelChunkWithLightPacket sent
                                && sent.x() == chunk.x() && sent.z() == chunk.z());
    }

    /**
     * Whether the latest pairing packet this client received for the entity spawned it (re-sends unpair and re-pair).
     */
    private static boolean isPairedWith(TestPlayer test, Entity entity) {
        boolean isPaired = false;
        for (Packet<?> packet : test.packets()) {
            if (packet instanceof ClientboundAddEntityPacket added && added.getId() == entity.getId()) {
                isPaired = true;
            } else if (isRemovalOf(packet, entity)) {
                isPaired = false;
            }
        }
        return isPaired;
    }

    private static boolean isRemovalOf(Packet<?> packet, Entity entity) {
        return packet instanceof ClientboundRemoveEntitiesPacket removal
                && removal.entityIds().contains(entity.getId());
    }

    private void scheduleMoving(TickedChecks checks) {
        checks.then("start observing client movement", () -> this.second.packets().clear());

        checks.until("client movement crosses a chunk boundary", () -> {
            ServerPlayer player = this.first.player();
            check(player.tickCount > this.joinTick, "registered player did not receive real ticks");
            if (this.moved < MOVES) {
                this.moved++;
                this.first.send(new ServerboundMovePlayerPacket.Pos(START_X + this.moved * MOVE_BLOCKS, player.getY(),
                        player.getZ(), true, false));
                return false;
            }

            check(player.getX() > START_X + 1.5, "client movement was not applied");
            check(player.chunkPosition().x() == CHUNKS.getLast().x(), "player did not cross the chunk boundary");
            return true;
        });

        checks.then("mobs spawn in the chunks, and up to the caps per player, that vanilla has",
                this::checkSpawningNearPlayers);
        checks.await("the other player receives movement", 10, () ->
                this.second.packets().stream().anyMatch(this::isFirstMoving));
    }

    private boolean isFirstMoving(Packet<?> packet) {
        ServerPlayer player = this.first.player();
        return switch (packet) {
            case ClientboundMoveEntityPacket move -> move.hasPosition() && move.getEntity(this.level) == player;
            case ClientboundEntityPositionSyncPacket sync -> sync.id() == player.getId();
            default -> false;
        };
    }

    /**
     * What follows from {@link PlayerPositions} against what vanilla does without them, with real players in the chunk
     * map: which chunks spawn mobs, and, with more and more mobs in chunks on both sides of the spawn distance, some
     * near only one player, in which of them another may spawn.
     */
    private void checkSpawningNearPlayers() {
        ChunkMap map = this.level.getChunkSource().chunkMap;
        List<LevelChunk> expected = new ArrayList<>();
        map.collectSpawningChunks(expected);
        LocalMobCapCalculator vanilla = new LocalMobCapCalculator(map);

        PlayerPositionsAccess access = (PlayerPositionsAccess) this.level;
        access.vanadium$setPlayerPositions(new PlayerPositions(this.level.players()));
        List<LevelChunk> found = new ArrayList<>();
        map.collectSpawningChunks(found);
        LocalMobCapCalculator caps = new LocalMobCapCalculator(map);
        access.vanadium$setPlayerPositions(null);
        check(!expected.isEmpty() && found.equals(expected),
                () -> found.size() + " spawning chunks, vanilla has " + expected.size());
        check(((LocalMobCapAccess) caps).vanadium$caps() != null
                && ((LocalMobCapAccess) vanilla).vanadium$caps() == null, "both calculators work the same way");

        List<ChunkPos> chunks = ChunkPos.rangeClosed(this.first.player().chunkPosition(), COUNTED_RADIUS).toList();
        List<MobCategory> categories = List.of(MobCategory.values());
        Random random = new Random(2026);
        int allowed = 0;
        for (int i = 1; i <= COUNTED_MOBS; i++) {
            ChunkPos counted = chunks.get(random.nextInt(chunks.size()));
            MobCategory category = categories.get(random.nextInt(categories.size()));
            caps.addMob(counted, category);
            vanilla.addMob(counted, category);
            for (ChunkPos chunk : chunks) {
                boolean isAllowed = vanilla.canSpawn(category, chunk);
                check(caps.canSpawn(category, chunk) == isAllowed, "after " + i + " mobs canSpawn(" + category + ", "
                        + chunk + ") was " + !isAllowed + ", vanilla " + isAllowed);
                allowed += isAllowed ? 1 : 0;
            }
        }
        check(allowed > 0, "no mob may spawn");
        check(categories.stream().noneMatch(category -> vanilla.canSpawn(category, chunks.get(chunks.size() / 2))),
                "a cap is not reached with all mobs");
    }

    private void scheduleEditing(TickedChecks checks) {
        checks.then("prepare a block edit visible to the other player", () ->
                this.level.setBlockAndUpdate(EDIT, Blocks.DIRT.defaultBlockState()));

        checks.then("player breaks the block through the packet handler", () -> {
            this.first.packets().clear();
            this.second.packets().clear();
            this.first.send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, EDIT, Direction.UP, 1));
        });

        checks.await("the block break reaches the world and the other player", 20, () ->
                this.level.getBlockState(EDIT).isAir() && this.second.packets().stream()
                        .flatMap(packet -> BlockUpdate.of(packet).stream())
                        .anyMatch(update -> update.pos().equals(EDIT) && update.state().isAir()));

        checks.then("a tracked entity is removed", () -> {
            this.second.packets().clear();
            this.pig.discard();
        });

        checks.await("the other player receives the entity removal", 20, () ->
                this.second.packets().stream().anyMatch(packet -> isRemovalOf(packet, this.pig)));
    }

    private void scheduleLeaving(TickedChecks checks) {
        checks.then("disconnect the first player", () -> {
            this.second.packets().clear();
            this.first.close();
        });

        checks.then("disconnect removes player membership and informs the remaining player", () -> {
            ServerPlayer left = this.first.player();
            UUID id = left.getUUID();
            check(this.server.getPlayerList().getPlayer(id) == null, "the player list still has who left");
            check(!this.level.players().contains(left), "the level's players still have who left");
            check(this.level.getEntity(left.getId()) == null, "the level still has the entity of who left");
            check(this.second.packets().stream().anyMatch(packet ->
                            packet instanceof ClientboundPlayerInfoRemovePacket removal
                                    && removal.profileIds().contains(id)),
                    "the remaining player was not told who left");
            this.second.close();
        });

        checks.then("all mock players and their connections are removed", () -> {
            check(this.server.getPlayerList().getPlayers().isEmpty(), "the player list is not empty");
            check(this.level.players().isEmpty(), "the level still has players");
            check(this.server.getConnection().getConnections().isEmpty(), "the server still has connections");
            System.out.println("PLAYER_CHECKS_PASSED players=2 join=1 movement=1 chunks=1 tracking=1 blockEdit=1"
                    + " disconnect=1");
        });
    }
}
