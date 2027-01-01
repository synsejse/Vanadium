package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.ChoreTrace;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A cow and a pig with turns of their own stand in pens beside a connected player, at negative coordinates. Whenever
 * the player holds what one of them follows, vanilla gets that one and the other keeps its turns. It gets them back as
 * soon as the food is put away or used up, or its holder is a spectator, far away or dead. A helmet does the same to
 * the cow for as long as there is anything of it.
 */
final class OnlookerChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-12, -26);

    /** In the chunk, along x and z. All within an animal's range for food, which is 10 blocks. */
    private static final int COW_X = 4;
    private static final int PIG_X = 11;
    private static final int PENS_Z = 4;
    private static final int PLAYER_IN_CHUNK = 8;

    /** Far out of that range, in blocks. */
    private static final int AWAY = 40;

    private static final int WALL_HEIGHT = 3;
    private static final int OTHER_SLOT = 1;
    private static final String NAME = "Tempter";
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ChoreTrace trace;

    /** What the animals stand on. */
    private final BlockPos cowFloor;
    private final BlockPos pigFloor;
    private final Vec3 spot;
    private final Animal cow;
    private final Animal pig;

    /** From the first steps on. */
    private TestClient client;
    private ServerPlayer player;

    /** What was put into the slot last that a step uses up. */
    private ItemStack stack = ItemStack.EMPTY;

    OnlookerChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.trace = new ChoreTrace(Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server"),
                Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level"));
        int floorY = this.level.getMinY() + GROUND_LAYERS - 1;
        this.cowFloor = CHUNK.getBlockAt(COW_X, floorY, PENS_Z);
        this.pigFloor = CHUNK.getBlockAt(PIG_X, floorY, PENS_Z);
        this.spot = Vec3.atBottomCenterOf(CHUNK.getBlockAt(PLAYER_IN_CHUNK, floorY + 1, PLAYER_IN_CHUNK));
        this.cow = this.create(EntityTypes.COW, this.cowFloor);
        this.pig = this.create(EntityTypes.PIG, this.pigFloor);
    }

    private Animal create(EntityType<? extends Animal> type, BlockPos floor) {
        Animal animal = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
        animal.snapTo(Vec3.atBottomCenterOf(floor.above()), 0, 0);
        return animal;
    }

    /** Has a client of its own and sets no gate. */
    void schedule(TickedChecks checks) {
        checks.then("onlooker: load a chunk and connect a player", () -> {
            // Not setChunkForced, which waits for the chunk.
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
            this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess());
        });
        checks.await("onlooker: the player is in the game and the chunk ticks entities", LIMIT, () -> {
            this.client.view().checkConnected();
            return this.client.view().status() == ClientView.Status.READY
                    && this.level.isPositionEntityTicking(this.cowFloor);
        });
        checks.then("onlooker: add a cow and a pig beside the player", () -> {
            this.player = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), "no player");
            this.placePlayer(this.spot);
            this.buildPen(this.cowFloor, Blocks.GLASS);
            this.buildPen(this.pigFloor, Blocks.GLASS);
            check(this.level.addFreshEntity(this.cow), "the cow was not added");
            check(this.level.addFreshEntity(this.pig), "the pig was not added");
        });
        this.awaitTurns(checks, "a player with empty hands", true, true);

        this.scheduleHands(checks);
        this.scheduleHolder(checks);
        this.scheduleEquipment(checks);
        this.scheduleDeath(checks);

        checks.then("onlooker: clear the pens and let the chunk go", () -> {
            this.client.close();
            this.cow.discard();
            this.pig.discard();
            this.buildPen(this.cowFloor, Blocks.AIR);
            this.buildPen(this.pigFloor, Blocks.AIR);
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    /** Each hand and each kind of change to it: another stack, another slot, and less of the same stack. */
    private void scheduleHands(TickedChecks checks) {
        checks.then("onlooker: take wheat", () -> this.hold(InteractionHand.MAIN_HAND, Items.WHEAT));
        this.awaitTurns(checks, "wheat", false, true);
        checks.then("onlooker: select another slot", () ->
                this.player.getInventory().setSelectedSlot(OTHER_SLOT));
        this.awaitTurns(checks, "wheat in the inventory", true, true);

        checks.then("onlooker: take a carrot on a stick in the other hand", () ->
                this.hold(InteractionHand.OFF_HAND, Items.CARROT_ON_A_STICK));
        this.awaitTurns(checks, "a carrot on a stick", true, false);
        checks.then("onlooker: use it up", () -> this.stack.shrink(1));
        this.awaitTurns(checks, "a stack that is used up", true, true);

        // A carrot is the pig's only by the item tags.
        checks.then("onlooker: take a carrot", () -> this.hold(InteractionHand.MAIN_HAND, Items.CARROT));
        this.awaitTurns(checks, "a carrot", true, false);
        checks.then("onlooker: take wheat instead", () -> this.hold(InteractionHand.MAIN_HAND, Items.WHEAT));
        this.awaitTurns(checks, "wheat instead of a carrot", false, true);
    }

    /** The wheat stays in the hand, and only whoever holds it changes. */
    private void scheduleHolder(TickedChecks checks) {
        checks.then("onlooker: become a spectator", () ->
                check(this.player.setGameMode(GameType.SPECTATOR), "the player is a spectator already"));
        this.awaitTurns(checks, "a spectator", true, true);
        checks.then("onlooker: be a spectator no more", () -> this.player.setGameMode(GameType.SURVIVAL));
        this.awaitTurns(checks, "a player again", false, true);

        checks.then("onlooker: go away", () -> this.placePlayer(this.spot.add(AWAY, 0, 0)));
        this.awaitTurns(checks, "a player far away", true, true);
        checks.then("onlooker: come back", () -> this.placePlayer(this.spot));
        this.awaitTurns(checks, "a player who is back", false, true);
        checks.then("onlooker: put the wheat away", () ->
                this.player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY));
        this.awaitTurns(checks, "empty hands again", true, true);
    }

    private void scheduleEquipment(TickedChecks checks) {
        checks.then("onlooker: give the cow a helmet", () -> {
            this.stack = new ItemStack(Items.IRON_HELMET);
            this.cow.setItemSlot(EquipmentSlot.HEAD, this.stack);
        });
        this.awaitTurns(checks, "a cow with a helmet", false, true);
        // The slot still has the stack, so only its count says that there is nothing.
        checks.then("onlooker: use the helmet up", () -> this.stack.shrink(1));
        this.awaitTurns(checks, "a cow without a helmet", true, true);
    }

    /** Last, as nobody answers the death screen. */
    private void scheduleDeath(TickedChecks checks) {
        checks.then("onlooker: take wheat once more", () -> this.hold(InteractionHand.MAIN_HAND, Items.WHEAT));
        this.awaitTurns(checks, "wheat once more", false, true);
        checks.then("onlooker: die", () -> this.player.setHealth(0.0F));
        this.awaitTurns(checks, "a dead player", true, true);
        checks.then("onlooker: the player has not come back to life", () ->
                check(!this.player.isAlive(), "the player is alive, so the cow's turns prove nothing"));
    }

    /** Which of the two animals have turns of their own in the end. Vanilla has the others. */
    private void awaitTurns(TickedChecks checks, String cause, boolean cow, boolean pig) {
        checks.await("onlooker: " + cause + ", so the cow " + (cow ? "has" : "hasn't") + " turns and the pig "
                + (pig ? "has" : "hasn't"), LIMIT, () -> {
            this.client.view().checkConnected();
            return this.trace.isAdopted(this.cow) == cow && this.trace.isAdopted(this.pig) == pig;
        });
    }

    private void hold(InteractionHand hand, Item item) {
        this.stack = new ItemStack(item);
        this.player.setItemInHand(hand, this.stack);
    }

    private void placePlayer(Vec3 to) {
        check(this.player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false),
                "the player was not placed");
    }

    /** The walls around one block of the floor. */
    private void buildPen(BlockPos floor, Block wall) {
        for (BlockPos pos : BlockPos.betweenClosed(floor.offset(-1, 1, -1), floor.offset(1, WALL_HEIGHT, 1))) {
            if (pos.getX() != floor.getX() || pos.getZ() != floor.getZ()) {
                this.level.setBlockAndUpdate(pos, wall.defaultBlockState());
            }
        }
    }
}
