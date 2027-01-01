package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.Observation.BlockChanged;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.EntityTeleported;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A pig's turn is held on its worker with a move that is worked out and not published. Until its release, and seen
 * through real connections, the cow beside it moves, a player breaks a block in the same section and gets the answer,
 * hoppers there and in the End move an item, and a player in the End sees another one walk. Nobody sees the pig's move
 * before the release, everyone does after it, and the files have each mob once, where the level had it last.
 */
final class IndependenceChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. All are in one section of the chunk 1, 1, but the watcher is in the next. */
    private static final Vec3 PIG = new Vec3(24.5, 0, 24.5);
    private static final Vec3 COW = new Vec3(26.0, 0, 24.5);
    private static final Vec3 MINER = new Vec3(18.5, 0, 18.5);
    private static final Vec3 WATCHER = new Vec3(36.5, 0, 24.5);
    private static final BlockPos GRASS = new BlockPos(18, 0, 20);
    private static final BlockPos BARREL = new BlockPos(17, 0, 30);

    /** In the void between the End's islands, where nobody is. */
    private static final BlockPos END_BARREL = new BlockPos(328, 64, 328);

    /** Gives the pig something to move for at once, away from the cow. In blocks per tick. */
    private static final Vec3 PUSH = new Vec3(-0.2, 0, 0);

    /** More than the cow could still have been on its way to a client when the turn was held. In blocks. */
    private static final double MIN_WALK = 1.0;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    /** Around the section, for the search through the saved entities. */
    private static final int SAVED_CHUNK_RADIUS = 4;
    private static final TicketType KEEP_SCENE = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    private static final Duration LOADING_LIMIT = Duration.ofSeconds(60);
    private static final Duration TURN_LIMIT = Duration.ofSeconds(30);

    /** The cow strolls when chance says so, every 6 s on average. */
    private static final Duration PROGRESS_LIMIT = Duration.ofSeconds(90);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_integration_checks", "release");

    /** A barrel under a hopper, and nothing else that touches them. */
    private record Transfer(ServerLevel level, BlockPos barrel) {
        void place() {
            this.level.setBlockAndUpdate(this.barrel, Blocks.BARREL.defaultBlockState());
            this.level.setBlockAndUpdate(this.barrel.above(), Blocks.HOPPER.defaultBlockState());
        }

        void begin() {
            this.container(this.barrel.above()).setItem(0, new ItemStack(Items.DIAMOND));
        }

        /** The item is in the barrel, and only there. */
        boolean isDone() {
            int waiting = this.container(this.barrel.above()).countItem(Items.DIAMOND);
            int moved = this.container(this.barrel).countItem(Items.DIAMOND);
            check(waiting + moved == 1, () -> "a hopper made " + (waiting + moved) + " items of one in " + this.level);
            if (moved == 0) {
                return false;
            }
            // Until the pig is released this is the only hopper with anything to move in its dimension.
            check(Objects.requireNonNull(WorldSimulation.of(this.level)).machines().installedTransfers() > 0,
                    () -> "the transfer in " + this.level + " never ran in a turn");
            return true;
        }

        private Container container(BlockPos pos) {
            if (this.level.getBlockEntity(pos) instanceof Container container) {
                return container;
            }
            throw new AssertionError("no container at " + pos + " in " + this.level);
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ServerLevel end;
    private final int groundY;
    private final BlockPos grass;
    private final List<Transfer> transfers;
    private final Mob pig;
    private final Mob cow;
    private final HeldMobTurn pigTurn;
    private final RemoteWalk remoteWalk;

    /** From {@link #connect} on. */
    private TestClient miner;
    private TestClient watcher;
    private List<TestClient> clients = List.of();
    private List<ClientView> views = List.of();

    /** What the clients are asked about came after these, in the order of {@link #views}. */
    private final long[] marks = new long[2];

    /** From {@link #act} on. The turns are counted again at the release. */
    private Vec3 cowStart = Vec3.ZERO;
    private int cowTurns;
    private int pigTurns;
    private int breaking;

    /** Everything has passed but the save. */
    private boolean isSettled;

    IndependenceChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the End");
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.grass = GRASS.above(this.groundY);
        this.transfers = List.of(new Transfer(this.level, BARREL.above(this.groundY)),
                new Transfer(this.end, END_BARREL));
        this.pig = this.create(EntityTypes.PIG, PIG);
        this.cow = this.create(EntityTypes.COW, COW);
        this.pigTurn = new HeldMobTurn(this.pig.getUUID());
        this.remoteWalk = new RemoteWalk(server, this.end);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> {
            this.release();
            this.remoteWalk.removePlayers();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.stopped());
    }

    private Mob create(EntityType<? extends Mob> type, Vec3 spot) {
        Mob mob = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
        mob.snapTo(this.onGround(spot), 0, 0);
        return mob;
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    /** Lets the held turn go on, also when the run has failed. */
    void release() {
        this.pigTurn.release();
    }

    /** The miner and the watcher, for steps after these: they stay connected until the server has stopped. */
    List<TestClient> clients() {
        return this.clients;
    }

    void schedule(TickedChecks checks) {
        checks.then("connect two players, and two for the End", this::connect);
        checks.await("all are in the game", LOADING_LIMIT, () -> this.seenByAll(view ->
                view.status() == ClientView.Status.READY) && this.remoteWalk.isConnected());
        checks.then("set the scene", this::setScene);
        checks.await("the players and chunks are in place", LOADING_LIMIT, this::isSceneReady);

        checks.then("add a pig and a cow", this::addMobs);
        checks.await("both have turns of their own and are in view", TURN_LIMIT, () ->
                this.pigTurn.turns(this.pig.getUUID()) > 0 && this.pigTurn.turns(this.cow.getUUID()) > 0
                        && this.seenByAll(view -> view.entity(this.pig.getId()) != null
                        && view.entity(this.cow.getId()) != null));
        checks.then("push the pig", () -> {
            this.mark();
            this.pig.push(PUSH);
        });
        checks.await("the pig's turn is held", TURN_LIMIT, () -> this.pigTurn.held() != null);
        checks.then("act while it is held", this::act);
        checks.await("the others go on while it is held", PROGRESS_LIMIT, () -> {
            this.checkPigHeld();
            return this.othersWentOn();
        });

        checks.then("release the turn", () -> {
            // Once more, because what follows must not count if the turn has ended by itself.
            this.checkPigHeld();
            this.pigTurns = this.pigTurn.turns(this.pig.getUUID());
            this.cowTurns = this.pigTurn.turns(this.cow.getUUID());
            this.mark();
            this.release();
        });
        checks.await("the pig's move is published, and both mobs have more turns", PROGRESS_LIMIT, () ->
                this.pigTurn.turns(this.pig.getUUID()) > this.pigTurns
                        && this.pigTurn.turns(this.cow.getUUID()) > this.cowTurns
                        && this.seenByAll(this::sawPigMove));

        // The other checks count on the miner and the watcher being the only players.
        checks.then("bring the two players back from the End", this.remoteWalk::comeBack);
        checks.await("they are where they logged in", LOADING_LIMIT, this.remoteWalk::isBack);
        checks.then("disconnect them", this.remoteWalk::closeClients);
        checks.await("they are gone", TURN_LIMIT, () -> this.remoteWalk.isGone()
                && this.seenByAll(view -> !this.remoteWalk.isSeenBy(view)));
    }

    private void connect() {
        this.level.getGameRules().set(GameRules.SPAWN_MOBS, false, this.server);
        this.miner = TestClient.connect("Miner", this.server.getPort(), this.server.registryAccess());
        this.watcher = TestClient.connect("Watcher", this.server.getPort(), this.server.registryAccess());
        this.clients = List.of(this.miner, this.watcher);
        this.views = List.of(this.miner.view(), this.watcher.view());
        this.remoteWalk.connect();

        // Not setChunkForced, which waits for the chunk.
        this.end.getChunkSource().updateChunkForced(ChunkPos.containing(END_BARREL), true);
        // The visibility checks take both players away. Keep these same entities until the shutdown save.
        this.level.getChunkSource().addTicketWithRadius(KEEP_SCENE, ChunkPos.containing(this.grass),
                SAVED_CHUNK_RADIUS);
    }

    private void setScene() {
        this.place("Miner", MINER);
        this.place("Watcher", WATCHER);
        this.remoteWalk.enterEnd();
    }

    private void place(String name, Vec3 spot) {
        ServerPlayer player = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(name), name);
        Vec3 to = this.onGround(spot);
        check(player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false), name + " was not placed");
    }

    private boolean isSceneReady() {
        return this.seenByAll(view -> view.status() == ClientView.Status.READY)
                && isAt(this.miner, this.onGround(MINER)) && isAt(this.watcher, this.onGround(WATCHER))
                && this.level.isPositionEntityTicking(this.pig.blockPosition())
                && this.end.isPositionEntityTicking(END_BARREL) && this.remoteWalk.isInPlace();
    }

    private static boolean isAt(TestClient client, Vec3 spot) {
        return client.view().placement().position().distanceTo(spot) < SAME_PLACE;
    }

    /** The clients get the mobs only after their chunk, so who has them in view also hears of its blocks. */
    private void addMobs() {
        check(this.level.getBlockState(this.grass.below()).is(Blocks.GRASS_BLOCK), "no floor under the mobs");
        this.level.setBlockAndUpdate(this.grass, Blocks.SHORT_GRASS.defaultBlockState());
        this.transfers.forEach(Transfer::place);
        this.remoteWalk.buildPlatform();

        this.pigTurn.install(this.level);
        check(this.level.addFreshEntity(this.pig), "the pig was not added");
        check(this.level.addFreshEntity(this.cow), "the cow was not added");
    }

    /** From here on everything that the next step waits for has to happen beside the held turn. */
    private void act() {
        this.checkPigHeld();
        this.mark();
        this.cowStart = this.cow.position();
        this.cowTurns = this.pigTurn.turns(this.cow.getUUID());
        check(SectionPos.of(this.cowStart).equals(SectionPos.of(this.pig.position())),
                "the cow is not in the pig's section");

        // Give the neighbour an impulse after the gate closes. Its own turns have to resolve and publish the
        // movement. Waiting for the cow to choose a stroll would make a successful check depend on its seed.
        this.cow.push(new Vec3(0.9, 0, 0));
        this.breaking = this.miner.startBreaking(this.grass, Direction.UP);
        this.transfers.forEach(Transfer::begin);
        this.remoteWalk.begin();
    }

    /** The turn has not ended, the pig has no other, and what this one has worked out is nowhere to be seen. */
    private void checkPigHeld() {
        this.pigTurn.checkHeldAlone();
        HeldMobTurn.Held held = Objects.requireNonNull(this.pigTurn.held());
        check(this.pig.position().distanceTo(held.planned()) >= SAME_PLACE,
                "the level has the pig where its unpublished turn wants it");

        for (int i = 0; i < this.views.size(); i++) {
            ClientView view = this.views.get(i);
            int id = this.pig.getId();
            check(view.find(this.marks[i], EntityMoved.class, move -> move.entity() == id
                    && move.position().distanceTo(held.planned()) < SAME_PLACE) == null
                    && view.find(this.marks[i], EntityTeleported.class, move -> move.entity() == id
                    && move.position().distanceTo(held.planned()) < SAME_PLACE) == null,
                    "a client saw the pig's move before it was published");
        }
    }

    private boolean othersWentOn() {
        boolean cowWalked = this.pigTurn.turns(this.cow.getUUID()) > this.cowTurns
                && this.seenByAll(this::sawCowWalk);
        boolean grassBroke = this.minerGotAnswer() && this.seenByAll(this::sawGrassBreak);
        boolean remoteWalkSeen = this.remoteWalk.isSeen();
        // All of them each time, because each also checks that no item was lost or doubled.
        int transfersDone = 0;
        for (Transfer transfer : this.transfers) {
            transfersDone += transfer.isDone() ? 1 : 0;
        }

        // What the clients still show of the pig has to be the published state, not just anything but the planned one.
        Vec3 published = Objects.requireNonNull(this.pigTurn.held()).published();
        return cowWalked && grassBroke && remoteWalkSeen && transfersDone == this.transfers.size()
                && this.seenByAll(view -> {
                    KnownEntity seen = view.entity(this.pig.getId());
                    return seen != null && seen.position().distanceTo(published) < SAME_PLACE;
                });
    }

    /** Far enough to be no move from before the hold, and still beside the pig. */
    private boolean sawCowWalk(ClientView view) {
        SectionPos section = SectionPos.of(this.pig.position());
        return view.find(this.markOf(view), EntityMoved.class, move -> move.entity() == this.cow.getId()
                && move.position().subtract(this.cowStart).horizontalDistance() >= MIN_WALK
                && SectionPos.of(move.position()).equals(section)) != null;
    }

    private boolean sawGrassBreak(ClientView view) {
        return view.find(this.markOf(view), BlockChanged.class, change ->
                change.block().equals(this.grass) && change.state().isAir()) != null;
    }

    /** With the acknowledgement the client gives up its prediction, so the change has to be there before it. */
    private boolean minerGotAnswer() {
        ClientView view = this.miner.view();
        // Both packets could have arrived since the last poll. Check their order in the decoded stream.
        boolean changed = false;
        for (Observation observation : view.since(this.markOf(view), Observation.class)) {
            if (observation instanceof BlockChanged update && update.block().equals(this.grass)) {
                changed = update.state().isAir();
            } else if (observation instanceof ActionsAcknowledged ack && ack.sequence() >= this.breaking) {
                check(changed, "the miner got the acknowledgement before the change");
                return true;
            }
        }
        return false;
    }

    private boolean sawPigMove(ClientView view) {
        Vec3 published = Objects.requireNonNull(this.pigTurn.held()).published();
        return view.find(this.markOf(view), EntityMoved.class, move -> move.entity() == this.pig.getId()
                && move.position().distanceTo(published) >= SAME_PLACE) != null;
    }

    private void mark() {
        for (int i = 0; i < this.marks.length; i++) {
            this.marks[i] = this.views.get(i).mark();
        }
    }

    private long markOf(ClientView view) {
        return this.marks[this.views.indexOf(view)];
    }

    /** Whether it holds for both clients, which must be connected. */
    private boolean seenByAll(Predicate<ClientView> condition) {
        boolean seen = true;
        for (ClientView view : this.views) {
            view.checkConnected();
            seen &= condition.test(view);
        }
        return seen;
    }

    /** In the tick that saves: what has happened is still so. */
    void checkSettled() {
        check(this.level.getBlockState(this.grass).isAir(), "the broken grass is back");
        for (Transfer transfer : this.transfers) {
            check(transfer.isDone(), "an item went back into its hopper");
        }
        check(this.pig.isAlive() && !this.pig.isRemoved(), () -> "the pig is gone: " + this.pig.getRemovalReason());
        check(this.cow.isAlive() && !this.cow.isRemoved(), () -> "the cow is gone: " + this.cow.getRemovalReason());
        this.level.getChunkSource().removeTicketWithRadius(KEEP_SCENE, ChunkPos.containing(this.grass),
                SAVED_CHUNK_RADIUS);
        this.isSettled = true;
    }

    /** After vanilla's shutdown has closed the files. What fails here keeps {@link LiveServer} from passing the run. */
    private void stopped() {
        try {
            check(this.remoteWalk.isGone(), "a player of the walk in the End was not removed");
            if (this.isSettled) {
                this.checkSaved();
            }
        } finally {
            this.clients.forEach(TestClient::close);
            this.remoteWalk.closeClients();
        }
    }

    private void checkSaved() {
        Path dimension = DimensionType.getStorageFolder(Level.OVERWORLD,
                this.server.getWorldPath(LevelResource.ROOT));
        RegionStorageInfo info = new RegionStorageInfo("independence", Level.OVERWORLD, "entities");
        try (RegionFileStorage storage = new RegionFileStorage(info, dimension.resolve("entities"), false)) {
            this.checkSaved(storage, this.pig);
            this.checkSaved(storage, this.cow);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Turns that ended after the level's last tick are not in the save, and no client has seen them. */
    private void checkSaved(RegionFileStorage storage, Mob mob) throws IOException {
        List<Vec3> saved = savedPositions(storage, mob.getUUID());
        check(saved.size() == 1, () -> mob + " was saved " + saved.size() + " times");

        check(saved.getFirst().equals(mob.position()), () -> mob + " was saved at " + saved.getFirst());
    }

    private static List<Vec3> savedPositions(RegionFileStorage storage, UUID mob) throws IOException {
        List<Vec3> positions = new ArrayList<>();
        ChunkPos center = ChunkPos.containing(BlockPos.containing(PIG));
        for (int x = center.x() - SAVED_CHUNK_RADIUS; x <= center.x() + SAVED_CHUNK_RADIUS; x++) {
            for (int z = center.z() - SAVED_CHUNK_RADIUS; z <= center.z() + SAVED_CHUNK_RADIUS; z++) {
                CompoundTag chunk = storage.read(new ChunkPos(x, z));
                if (chunk == null) {
                    continue;
                }

                ListTag entities = chunk.getListOrEmpty("Entities");
                for (int i = 0; i < entities.size(); i++) {
                    CompoundTag entity = entities.getCompoundOrEmpty(i);
                    if (entity.read("UUID", UUIDUtil.CODEC).filter(mob::equals).isPresent()) {
                        positions.add(entity.read("Pos", Vec3.CODEC).orElseThrow());
                    }
                }
            }
        }
        return positions;
    }
}
