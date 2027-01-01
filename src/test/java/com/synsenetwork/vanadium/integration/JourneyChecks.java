package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.chunk.Arrivals;
import com.synsenetwork.vanadium.chunk.TravellerAccess;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TestPlayer;
import com.synsenetwork.vanadium.tick.Attempt;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.entity.vehicle.minecart.MinecartChest;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Portal;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What can happen to those who wait for the other side of a portal ({@link Arrivals}): somebody moves them, hits them,
 * saves them or removes them, they leave the game, or the other side cannot be loaded. They may have entered it on the
 * move, or on the way to what they were about to hit. And to a player who waits for the place to respawn.
 */
final class JourneyChecks {
    private static final BlockPos ANCHOR = new BlockPos(40_008, 200, 40_008);
    private static final int CARGO = 5;
    private static final int CHANGE_SECONDS = 10;

    /** A portal whose other side is there, or cannot be loaded, once the test says so. */
    private static final class Gate implements Portal {
        private final ServerLevel to;
        private final Vec3 place;
        private final CompletableFuture<Void> loaded = new CompletableFuture<>();
        private int asked;

        Gate(ServerLevel to, Vec3 place) {
            this.to = to;
            this.place = place;
        }

        @Override
        public TeleportTransition getPortalDestination(ServerLevel level, Entity entity, BlockPos pos) {
            this.asked++;
            if (!this.loaded.isDone()) {
                throw Attempt.end(() -> this.loaded);
            }

            return new TeleportTransition(this.to, this.place, Vec3.ZERO, 0, 0, TeleportTransition.DO_NOTHING);
        }
    }

    /** Fails to find a place to respawn while it is {@link #lost}. */
    private static final class Player extends ServerPlayer {
        private boolean lost;

        Player(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
            super(server, level, profile, information);
        }

        @Override
        public TeleportTransition findRespawnPositionAndUseSpawnBlock(
                boolean consume, TeleportTransition.PostTeleportTransition then) {
            if (this.lost) {
                throw new IllegalStateException("a test player has no place to respawn");
            }

            return super.findRespawnPositionAndUseSpawnBlock(consume, then);
        }
    }

    /**
     * Who enters a portal of their own on the move.
     *
     * @param entered where they were then
     */
    private record Passage(Entity traveller, Gate gate, Vec3 entered) {
    }

    private final ServerLevel level;
    private final ServerLevel nether;
    private final Arrivals arrivals = LiveServer.vanadium().arrivals();
    private final BlockPos ground;

    /** Where the pigs are. They still have to tick once both players are gone. */
    private final List<ChunkPos> chunks;
    private final Gate gate;

    /** Its other side cannot be loaded. */
    private final Gate broken;
    private TestPlayer rider;
    private TestPlayer leaver;

    /** The pigs, by what happens to them. */
    private Pig saved;
    private Pig moved;
    private Pig removed;
    private Pig turnedAway;
    private Pig mount;

    private Vec3 movedTo;

    /** Of those who must not tick on the way, then of those who go on. */
    private final Map<Entity, Integer> ticks = new HashMap<>();

    private final List<Passage> passages = new ArrayList<>();

    /** The pearl's owner, whom the arrow is about to hit. */
    private Pig target;

    private Player dead;

    /** Whether a search went on after another thread's change, which had not failed either. */
    private final List<Boolean> undisturbed = new ArrayList<>();

    /** Of the search that never ends. */
    private int steps;

    JourneyChecks(ServerLevel level) {
        this.level = level;
        this.nether = Objects.requireNonNull(level.getServer().getLevel(Level.NETHER), "no Nether");
        this.ground = level.getRespawnData().pos().atY(240);
        this.chunks = List.of(ChunkPos.containing(this.ground.west(4)), ChunkPos.containing(this.ground.east(4)));
        this.gate = new Gate(this.nether, new Vec3(8.5, 200, 8.5));
        this.broken = new Gate(this.nether, Vec3.ZERO);
    }

    void schedule(TickedChecks checks) {
        checks.then("journeys: two players and some pigs gather", () -> {
            this.fillFloor(Blocks.STONE);
            for (ChunkPos chunk : this.chunks) {
                this.level.setChunkForced(chunk.x(), chunk.z(), true);
            }
            this.nether.setChunkForced(0, 0, true);
            for (BlockPos pos : BlockPos.betweenClosed(ANCHOR.offset(-1, -1, -1), ANCHOR.offset(1, -1, 1))) {
                this.nether.setBlock(pos, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            this.nether.setBlock(ANCHOR,
                    Blocks.RESPAWN_ANCHOR.defaultBlockState().setValue(RespawnAnchorBlock.CHARGE, 2),
                    Block.UPDATE_CLIENTS);

            this.rider = TestPlayer.joinRecording(this.level, "Rider", Vec3.atBottomCenterOf(this.ground.west(2)),
                    Player::new);
            this.leaver = TestPlayer.joinRecording(this.level, "Leaver", Vec3.atBottomCenterOf(this.ground.east(2)));
            this.saved = this.floatingPig(this.ground.offset(-4, 4, 0));
            this.moved = this.floatingPig(this.ground.offset(-2, 4, 0));
            this.removed = this.floatingPig(this.ground.offset(0, 4, 0));
            this.turnedAway = this.floatingPig(this.ground.offset(2, 4, 0));
            this.mount = this.floatingPig(this.ground.offset(4, 4, 0));
        });

        checks.awaitAsync("journeys: the players have loaded", 150, () ->
                this.rider.player().connection.hasClientLoaded() && this.leaver.player().connection.hasClientLoaded()
                        && this.level.isPositionEntityTicking(this.ground));
        this.schedulePortals(checks);
        this.scheduleMoving(checks);
        this.scheduleRespawn(checks);
        this.scheduleClient(checks);

        checks.then("journeys: clean up", () -> {
            for (Pig pig : this.pigs()) {
                pig.discard();
            }
            this.rider.close();
            this.fillFloor(Blocks.AIR);
            for (ChunkPos chunk : this.chunks) {
                this.level.setChunkForced(chunk.x(), chunk.z(), false);
            }
            this.nether.setChunkForced(0, 0, false);
            System.out.println("JOURNEY_CHECKS_PASSED");
        });
    }

    private void fillFloor(Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(this.ground.offset(-3, -1, -3), this.ground.offset(3, -1, 3))) {
            this.level.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    private Pig floatingPig(BlockPos pos) {
        Pig pig = new Pig(EntityTypes.PIG, this.level);
        pig.setNoAi(true);
        pig.setNoGravity(true);
        pig.setPos(Vec3.atBottomCenterOf(pos));
        check(this.level.addFreshEntity(pig), "the pig was not added");
        return pig;
    }

    private List<Pig> pigs() {
        return List.of(this.saved, this.moved, this.removed, this.turnedAway, this.mount);
    }

    private void schedulePortals(TickedChecks checks) {
        checks.then("journeys: they set out, one player on a pig", () -> {
            check(this.rider.player().startRiding(this.mount, true, false), "the player cannot ride");
            for (Pig pig : this.pigs()) {
                pig.setAsInsidePortal(pig == this.turnedAway ? this.broken : this.gate, pig.blockPosition());
            }
            ServerPlayer leaving = this.leaver.player();
            leaving.setAsInsidePortal(this.gate, leaving.blockPosition());
        });

        // The one who is turned away is not among those who ask the gate, but the leaver is.
        checks.awaitAsync("journeys: the other side is not there for any of them", 40, () ->
                this.gate.asked == this.pigs().size() && this.broken.asked == 1);

        checks.then("journeys: all of them wait", () -> {
            for (Pig pig : this.pigs()) {
                check(isTravelling(pig), pig + " does not wait");
                this.ticks.put(pig, pig.tickCount);
            }
            check(isTravelling(this.leaver.player()), this.leaver.player() + " does not wait");
            this.ticks.put(this.rider.player(), this.rider.player().tickCount);
            check(this.savedCooldown(this.saved) == 0,
                    "who is saved on the way must not enter a portal once they are loaded again");
            for (Entity hit : List.of(this.mount, this.rider.player())) {
                check(!hit.hurtServer(this.level, this.level.damageSources().generic(), 1),
                        hit + " was hurt on the way");
            }

            this.movedTo = this.moved.position().add(0, 2, 0);
            this.moved.setPos(this.movedTo);
            this.removed.discard();
            this.leaver.close();
        });

        checks.then("journeys: the other side is there, or cannot be loaded", () -> {
            for (Map.Entry<Entity, Integer> entry : this.ticks.entrySet()) {
                check(entry.getKey().tickCount == entry.getValue(), entry.getKey() + " ticked on the way");
            }
            this.gate.loaded.complete(null);
            this.broken.loaded.completeExceptionally(new IllegalStateException("a test's portal leads nowhere"));
        });

        checks.awaitAsync("journeys: nobody waits any more", 40, () ->
                this.pigs().stream().noneMatch(JourneyChecks::isTravelling) && !isTravelling(this.leaver.player()));
        checks.then("journeys: everybody is where they should be", this::checkArrivals);
        // Not necessarily in the next tick, which may be out of time.
        checks.awaitAsync("journeys: who stayed goes on", 20, () ->
                this.moved.tickCount > this.ticks.get(this.moved)
                        && this.turnedAway.tickCount > this.ticks.get(this.turnedAway));
        checks.then("journeys: the rider gets off", () -> this.rider.player().stopRiding());
    }

    private void checkArrivals() {
        Pig saved = (Pig) this.arrived(this.saved);
        check(saved.isOnPortalCooldown(), "the pig may go back at once");
        Pig mount = (Pig) this.arrived(this.mount);
        ServerPlayer player = this.rider.player();
        check(player.level() == this.nether && player.getVehicle() == mount,
                player + " rides " + player.getVehicle() + ", not " + mount);
        check(this.moved.level() == this.level && this.moved.position().equals(this.movedTo),
                this.moved + " left from where it had not entered");
        check(!this.turnedAway.isRemoved() && this.turnedAway.isOnPortalCooldown(),
                this.turnedAway + " is gone, or tries again at once");

        ServerPlayer left = this.leaver.player();
        for (Entity gone : List.of(this.removed, left)) {
            check(this.nether.getEntity(gone.getUUID()) == null && this.level.getEntity(gone.getUUID()) == null,
                    gone + " is back");
        }
        check(this.level.getServer().getPlayerList().getPlayer(left.getUUID()) == null, "who left the game is back");

        this.ticks.put(this.moved, this.moved.tickCount);
        this.ticks.put(this.turnedAway, this.turnedAway.tickCount);
        this.saved = saved;
        this.mount = mount;
    }

    /** What the traveller has become in the Nether. */
    private Entity arrived(Entity traveller) {
        return Objects.requireNonNull(this.nether.getEntity(traveller.getUUID()), () -> traveller + " did not arrive");
    }

    private int savedCooldown(Entity entity) {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                this.level.registryAccess());
        entity.saveWithoutId(output);
        return output.buildResult().getIntOr("PortalCooldown", -1);
    }

    private static boolean isTravelling(Entity entity) {
        return ((TravellerAccess) entity).vanadium$isTravelling();
    }

    /**
     * A minecart and lit TNT handle the portal first in their tick and move afterwards: they depart from where that
     * tick leaves them. A pearl and an arrow have left when they would hit something in the tick in which they enter.
     */
    private void scheduleMoving(TickedChecks checks) {
        BlockPos stand = this.ground.offset(0, 3, 2);

        checks.then("journeys: a minecart and TNT fall through portals, a pearl and an arrow fly into them", () -> {
            this.target = this.floatingPig(stand);
            MinecartChest cart = new MinecartChest(EntityTypes.CHEST_MINECART, this.level);
            cart.setItem(0, new ItemStack(Items.STONE, CARGO));
            cart.setPos(Vec3.atBottomCenterOf(this.ground.offset(-3, 3, 2)));
            PrimedTnt tnt = new PrimedTnt(this.level, this.ground.getX() - 1.5, this.ground.getY() + 3,
                    this.ground.getZ() + 2.5, null);
            ThrownEnderpearl pearl = new ThrownEnderpearl(this.level, this.target, new ItemStack(Items.ENDER_PEARL));
            pearl.setPos(Vec3.atBottomCenterOf(this.ground.offset(2, 1, 2)));
            pearl.setDeltaMovement(0, -2, 0);
            Arrow arrow = new Arrow(this.level, this.target.getX() + 1.5, this.target.getY() + 0.4,
                    this.target.getZ(), new ItemStack(Items.ARROW), null);
            arrow.setDeltaMovement(-2, 0, 0);

            for (Entity traveller : List.of(cart, tnt, pearl, arrow)) {
                Gate own = new Gate(this.nether, new Vec3(2.5 + 4 * this.passages.size(), 200, 2.5));
                this.passages.add(new Passage(traveller, own, traveller.position()));
                check(this.level.addFreshEntity(traveller), traveller + " was not added");
                traveller.setAsInsidePortal(own, traveller.blockPosition());
            }
        });

        checks.awaitAsync("journeys: the other side is not there for any of these", 40, () ->
                this.passages.stream().allMatch(passage -> passage.gate.asked == 1));

        checks.then("journeys: they wait where they have come to", () -> {
            for (Passage passage : this.passages) {
                Entity traveller = passage.traveller;
                check(isTravelling(traveller) && !traveller.position().equals(passage.entered),
                        traveller + " does not wait, or still stands where it entered");
            }
            for (Passage passage : this.passages) {
                passage.gate.loaded.complete(null);
            }
        });

        checks.awaitAsync("journeys: these have left", 40, () ->
                this.passages.stream().noneMatch(passage -> isTravelling(passage.traveller)));

        checks.then("journeys: they have arrived without hitting anything", () -> {
            List<Entity> arrived = this.passages.stream().map(passage -> this.arrived(passage.traveller)).toList();
            check(this.target.position().equals(Vec3.atBottomCenterOf(stand)),
                    "the pearl took its owner to " + this.target.position());
            check(this.target.getHealth() == this.target.getMaxHealth(), "the arrow hit " + this.target);
            ItemStack cargo = ((MinecartChest) arrived.getFirst()).removeItemNoUpdate(0);
            check(cargo.getCount() == CARGO, "the minecart arrived with " + cargo);
            for (Entity traveller : arrived) {
                traveller.discard();
            }
            this.target.discard();
        });
    }

    /** The search looks at the anchor without using it. Then the respawn takes one charge. */
    private void scheduleRespawn(TickedChecks checks) {
        ChunkPos anchor = ChunkPos.containing(ANCHOR);
        checks.awaitAsync("journeys: the respawn anchor's chunk is unloaded", 300, () ->
                this.nether.getChunkSource().getChunkNow(anchor.x(), anchor.z()) == null);

        checks.then("journeys: a player dies, and there is no place to respawn", () -> {
            this.dead = (Player) this.rider.player();
            this.dead.setRespawnPosition(new ServerPlayer.RespawnConfig(
                    LevelData.RespawnData.of(Level.NETHER, ANCHOR, 0, 0), false), false);
            this.dead.lost = true;
            this.dead.kill(this.dead.level());
            check(this.dead.isDeadOrDying(), "they live");
            this.respawn();
        });

        checks.awaitAsync("journeys: they stay on the death screen, and leave the level", 60, () ->
                this.dead.isRemoved());

        checks.then("journeys: they are still dead, and try again", () -> {
            check(this.rider.player() == this.dead && this.dead.isDeadOrDying(), "they are back");
            check(!this.nether.players().contains(this.dead), this.dead + " is still a player of " + this.nether);
            this.dead.lost = false;
            this.respawn();
        });

        checks.awaitAsync("journeys: they respawn", 400, () -> this.rider.player() != this.dead);

        checks.then("journeys: they stand at the anchor, which has lost one charge", () -> {
            ServerPlayer player = this.rider.player();
            BlockPos at = player.blockPosition();
            check(player.level() == this.nether && at.distManhattan(ANCHOR) <= 3,
                    "they are at " + at + " in " + player.level());
            int charge = this.nether.getBlockState(ANCHOR).getValue(RespawnAnchorBlock.CHARGE);
            check(charge == 1, "of two charges, " + charge + " are left");
        });
    }

    private void respawn() {
        this.rider.send(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
    }

    /** An integrated server's client changes blocks of its own level, also while the server thread searches. */
    private void scheduleClient(TickedChecks checks) {
        checks.then("journeys: another thread changes a block during a search, and while one is prepared", () -> {
            this.arrivals.search(this::changeElsewhere, _ -> {
            }, failure -> {
                throw failure;
            });
            this.arrivals.prepare(this::changeElsewhere);
        });

        checks.awaitAsync("journeys: both have ended", 40, () -> this.undisturbed.size() == 2);
        checks.then("journeys: that thread's change was none of theirs", () ->
                check(!this.undisturbed.contains(false), "undisturbed: " + this.undisturbed));
    }

    /** What the searches look for. Returns whether this one was undisturbed. */
    private boolean changeElsewhere() {
        CompletableFuture<Void> change = CompletableFuture.runAsync(this.arrivals::beforeChange);
        boolean hasFailed = change.handle((_, failure) -> failure != null)
                .orTimeout(CHANGE_SECONDS, TimeUnit.SECONDS).join();
        boolean isUndisturbed = !hasFailed && this.arrivals.isSearching();
        this.undisturbed.add(isUndisturbed);
        return isUndisturbed;
    }

    /** Starts a search that needs one more chunk whenever one has come. It must not keep the server from stopping. */
    void searchUntilStopped() {
        this.arrivals.search(this::lookFurther, _ -> {
            throw new IllegalStateException("the search has ended");
        }, failure -> {
            throw failure;
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            check(this.steps > 0, "the search has not begun");
            System.out.println("JOURNEY_SEARCH_LEFT steps=" + this.steps);
        });
    }

    private BlockState lookFurther() {
        BlockPos next = new BlockPos(60_008 + 16 * this.steps, 200, 60_008);
        this.steps++;
        return this.level.getBlockState(next);
    }
}
