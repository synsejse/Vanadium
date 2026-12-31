package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.chunk.TravellerAccess;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Who goes through a portal or respawns waits alone for the chunks on the other side: the tick that starts the journey
 * ends without them, and until the traveller has arrived they neither tick nor get hurt.
 */
final class ArrivalChecks {
    private static final BlockPos FAR = new BlockPos(-80_008, 200, 80_008);
    private static final BlockPos GATEWAY = ServerLevel.END_SPAWN_POINT.offset(5, 5, 0);
    private static final double OUTER_ISLANDS = 500;

    /** Around an exit, in blocks. */
    private static final int PORTAL_SEARCH_RADIUS = 48;

    /** A new Nether portal is two blocks wide and three high. */
    private static final int PORTAL_BLOCKS = 6;

    private final ServerLevel level;
    private final MinecraftServer server;
    private final ServerLevel end;
    private final ServerLevel nether;
    private final BlockPos portal;
    private TestPlayer client;

    /** The player until they respawn, which replaces them. */
    private ServerPlayer before;
    private final List<Pig> pair = new ArrayList<>();
    private Pig pig;

    /** The traveller's when it was first seen to wait. */
    private int ticks;

    /** For how many ticks the player waited for the End, then for the Nether, and the pig behind the gateway. */
    private int waitedForEnd;
    private int waitedForNether;
    private int waitedAtGateway;

    ArrivalChecks(ServerLevel level) {
        this.level = level;
        this.server = level.getServer();
        this.end = Objects.requireNonNull(this.server.getLevel(Level.END), "no End");
        this.nether = Objects.requireNonNull(this.server.getLevel(Level.NETHER), "no Nether");
        this.portal = level.getRespawnData().pos().atY(230);
    }

    void schedule(TickedChecks checks) {
        checks.then("arrivals: a player joins", () -> {
            this.fillFloor(Blocks.STONE);
            this.client = TestPlayer.joinRecording(this.level, "Wanderer", Vec3.atBottomCenterOf(this.portal));
        });

        checks.awaitAsync("arrivals: their client has loaded", 100, () ->
                this.client.player().connection.hasClientLoaded());
        this.schedulePair(checks);
        this.scheduleEndPortal(checks);
        this.scheduleCredits(checks);
        this.scheduleRespawn(checks);
        this.scheduleWait(checks);
        this.scheduleFallingBlock(checks);
        this.scheduleGateway(checks);

        checks.then("arrivals: clean up", () -> {
            this.pig.discard();
            this.client.close();
            this.fillFloor(Blocks.AIR);
            System.out.println("ARRIVAL_CHECKS_PASSED");
        });
    }

    private void fillFloor(Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(this.portal.offset(-2, -1, -2), this.portal.offset(2, -1, 2))) {
            this.level.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    /** Neither finds a portal in the Nether when it leaves, but the second to arrive uses what the first has built. */
    private void schedulePair(TickedChecks checks) {
        BlockPos entrance = this.portal.north(2);

        checks.then("arrivals: two pigs enter a new Nether portal together", () -> {
            this.level.setBlock(entrance, Blocks.NETHER_PORTAL.defaultBlockState(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            for (int i = 0; i < 2; i++) {
                this.pair.add(floatingPig(this.level, entrance));
            }
        });

        checks.awaitAsync("arrivals: they reach the Nether", 400, () ->
                this.pair.stream().allMatch(traveller -> this.nether.getEntity(traveller.getUUID()) != null));

        checks.then("arrivals: they came out of the same portal", () -> {
            List<Entity> arrived = this.pair.stream()
                    .map(traveller -> Objects.requireNonNull(this.nether.getEntity(traveller.getUUID()))).toList();
            BlockPos exit = arrived.getFirst().blockPosition();
            long blocks = this.countPortalBlocks(exit);
            check(blocks == PORTAL_BLOCKS, blocks + " portal blocks around " + exit);
            for (Entity traveller : arrived) {
                traveller.discard();
            }
            this.level.setBlock(entrance, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        });
    }

    /** In the Nether. */
    private long countPortalBlocks(BlockPos exit) {
        return this.nether.getPoiManager().getInSquare(type -> type.is(PoiTypes.NETHER_PORTAL), exit,
                PORTAL_SEARCH_RADIUS, PoiManager.Occupancy.ANY).count();
    }

    private static Pig floatingPig(ServerLevel level, BlockPos pos) {
        Pig pig = Objects.requireNonNull(EntityTypes.PIG.create(level, EntitySpawnReason.COMMAND), "no pig");
        pig.setNoGravity(true);
        pig.setPos(Vec3.atBottomCenterOf(pos));
        check(level.addFreshEntity(pig), "the pig was not added");
        return pig;
    }

    private void scheduleEndPortal(TickedChecks checks) {
        checks.then("arrivals: they stand in an End portal", () -> {
            check(!isThere(this.end, ServerLevel.END_SPAWN_POINT), "the other side is already loaded");
            this.level.setBlock(this.portal, Blocks.END_PORTAL.defaultBlockState(), Block.UPDATE_CLIENTS);
        });

        checks.awaitAsync("arrivals: they reach the End", 400, () -> {
            ServerPlayer player = this.client.player();
            if (player.level() == this.end) {
                check(isThere(this.end, player.blockPosition()), "they arrived before the End did");
                check(this.waitedForEnd > 0, "nobody saw them wait");
                return true;
            }
            if (!isTravelling(player)) {
                return false;
            }

            if (this.waitedForEnd == 0) {
                check(!isThere(this.end, ServerLevel.END_SPAWN_POINT), "the tick waited for the End");
                this.ticks = player.tickCount;
            }
            this.waitedForEnd++;
            check(player.tickCount == this.ticks, "they ticked on their way");
            check(!player.hurtServer(this.level, this.level.damageSources().generic(), 1),
                    "they were hurt on their way");
            return false;
        });

        checks.then("arrivals: the portal goes", () ->
                this.level.setBlock(this.portal, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS));
    }

    private void scheduleCredits(TickedChecks checks) {
        // It begins with the arrival, and standing in a portal renews it.
        checks.awaitAsync("arrivals: they may use a portal again", 40, () ->
                !this.client.player().isOnPortalCooldown());

        checks.then("arrivals: they leave the End", () -> {
            this.before = this.client.player();
            check(this.before.level() == this.end, "the portal sent them back");
            this.client.packets().clear();
            this.end.setBlock(this.before.blockPosition(), Blocks.END_PORTAL.defaultBlockState(),
                    Block.UPDATE_CLIENTS);
        });

        checks.awaitAsync("arrivals: they see the credits", 40, () ->
                this.client.packets().stream().anyMatch(packet -> packet instanceof ClientboundGameEventPacket event
                        && event.getEvent() == ClientboundGameEventPacket.WIN_GAME));

        checks.then("arrivals: they have seen enough", () -> {
            check(this.before.isRemoved() && this.before.wonGame, "they are still in the End");
            this.respawn();
        });

        this.awaitRespawn(checks, "at the world's spawn", () ->
                check(this.client.player().level() == this.level,
                        "they respawned in " + this.client.player().level()));
    }

    private void scheduleRespawn(TickedChecks checks) {
        checks.then("arrivals: they die, and will respawn where nobody has been", () -> {
            check(!isThere(this.level, FAR), "the terrain at " + FAR + " exists");
            this.before = this.client.player();
            this.before.setRespawnPosition(new ServerPlayer.RespawnConfig(
                    LevelData.RespawnData.of(Level.OVERWORLD, FAR, 0, 0), true), false);
            this.before.kill(this.level);
            check(this.before.isDeadOrDying(), "they live");
            this.respawn();
        });

        checks.then("arrivals: the tick did not wait for the terrain", () -> {
            check(this.client.player() == this.before && !isThere(this.level, FAR), "they respawned at once");
            // An impatient player clicks again.
            this.respawn();
        });

        this.awaitRespawn(checks, "in the new terrain", () ->
                check(this.client.player().blockPosition().equals(FAR) && isThere(this.level, FAR),
                        "they respawned at " + this.client.player().position()));
    }

    private void respawn() {
        this.client.send(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
    }

    /** @param verify what else is true of the {@link #client}'s new player */
    private void awaitRespawn(TickedChecks checks, String where, Runnable verify) {
        checks.awaitAsync("arrivals: they respawn " + where, 400, () -> this.client.player() != this.before);

        checks.then("arrivals: they are alive " + where, () -> {
            ServerPlayer player = this.client.player();
            check(player.isAlive() && this.server.getPlayerList().getPlayer(player.getUUID()) == player,
                    "they are not back");
            verify.run();
            this.client.send(new ServerboundPlayerLoadedPacket());
        });
    }

    /** Who has to wait in a portal finds the other side loaded when it takes them. */
    private void scheduleWait(TickedChecks checks) {
        ChunkPos exit = ChunkPos.containing(BlockPos.containing(FAR.getX() / 8.0, 0, FAR.getZ() / 8.0));

        checks.then("arrivals: they wait in a Nether portal", () -> {
            check(!isThere(this.nether, exit.getWorldPosition()), "the other side is already loaded");
            LiveServer.runCommand(this.server, "gamerule players_nether_portal_default_delay 100000");
            this.level.setBlock(FAR, Blocks.NETHER_PORTAL.defaultBlockState(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        });

        checks.awaitAsync("arrivals: the other side is loaded for them", 600, () -> {
            check(this.client.player().level() == this.level && !isTravelling(this.client.player()),
                    "they have left");
            return ChunkPos.rangeClosed(exit, 2).allMatch(chunk -> isThere(this.nether, chunk.getWorldPosition()));
        });

        checks.then("arrivals: the portal takes them", () -> {
            check(this.countPortalBlocks(exit.getWorldPosition()) == 0, "the preparation has built a portal");
            LiveServer.runCommand(this.server, "gamerule players_nether_portal_default_delay 0");
        });

        checks.awaitAsync("arrivals: they are in the Nether", 40, () -> {
            if (isTravelling(this.client.player())) {
                this.waitedForNether++;
            }
            return this.client.player().level() == this.nether;
        });

        checks.then("arrivals: they arrived at once", () -> {
            check(this.waitedForNether <= 1, "they waited " + this.waitedForNether + " ticks");
            LiveServer.runCommand(this.server, "gamerule players_nether_portal_default_delay 80");
        });
    }

    /** Vanilla makes two blocks of one, and keeps it that way on purpose. */
    private void scheduleFallingBlock(TickedChecks checks) {
        checks.then("arrivals: sand falls into an End portal and lands there", () -> {
            // The player is far away now.
            this.level.getChunkSource().addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(this.portal), 3);
            this.level.setBlock(this.portal, Blocks.END_PORTAL.defaultBlockState(), Block.UPDATE_CLIENTS);
            // Fast enough to touch the portal and the ground below it in the same tick.
            FallingBlockEntity.fall(this.level, this.portal.above(), Blocks.SAND.defaultBlockState())
                    .setDeltaMovement(0, -2, 0);
        });

        checks.awaitAsync("arrivals: it lands in the End, as a block and as an item", 100, () -> {
            // The ground there is the platform's.
            BlockPos landing = ServerLevel.END_SPAWN_POINT.below();
            if (!isThere(this.end, landing)) {
                return false;
            }

            List<ItemEntity> items = this.end.getEntitiesOfClass(ItemEntity.class, new AABB(landing).inflate(4));
            return items.stream().anyMatch(item -> item.getItem().is(Items.SAND))
                    && this.end.getBlockState(landing).is(Blocks.SAND);
        });

        checks.then("arrivals: the portal goes again", () ->
                this.level.setBlock(this.portal, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS));
    }

    /**
     * The first use of a gateway looks for a place far out, in chunks that do not exist yet, and builds the exit there.
     */
    private void scheduleGateway(TickedChecks checks) {
        checks.then("arrivals: a pig enters a new gateway", () -> {
            this.end.setBlockAndUpdate(GATEWAY, Blocks.END_GATEWAY.defaultBlockState());
            this.pig = floatingPig(this.end, GATEWAY);
        });

        checks.awaitAsync("arrivals: the pig comes out far away", 600, () -> {
            if (!isTravelling(this.pig)) {
                return this.pig.getX() > OUTER_ISLANDS;
            }

            if (this.waitedAtGateway == 0) {
                this.ticks = this.pig.tickCount;
            }
            this.waitedAtGateway++;
            check(this.pig.tickCount == this.ticks, "the pig ticked on its way");
            return false;
        });

        checks.then("arrivals: the server did not wait with the pig", () ->
                check(this.waitedAtGateway > 1, "it arrived after " + this.waitedAtGateway + " ticks"));
    }

    private static boolean isTravelling(Entity entity) {
        return ((TravellerAccess) entity).vanadium$isTravelling();
    }

    private static boolean isThere(ServerLevel level, BlockPos pos) {
        ChunkPos chunk = ChunkPos.containing(pos);
        return level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null;
    }
}
