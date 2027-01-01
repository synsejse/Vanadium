package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.interest.ChunkInterest;
import com.synsenetwork.vanadium.interest.InterestIndex;
import com.synsenetwork.vanadium.interest.InterestMember;
import com.synsenetwork.vanadium.interest.InterestProgress;
import com.synsenetwork.vanadium.interest.InterestedEntityAccess;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.EntitySpawned;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A herd in one chunk with negative coordinates, a player in it, one far away, and one who visits it. After each of
 * their moves the server shows them exactly the entities that vanilla's rule gives them, which is written out here
 * again and applied to every tracked entity of the level. Meanwhile the herd around a player isn't tested at all, and
 * the clients have what the server thinks they have.
 */
final class InterestChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Out of sight of what the other checks build and of whoever stays with them. */
    private static final ChunkPos CHUNK = new ChunkPos(-30, 12);
    private static final int MIDDLE = 8;
    private static final int HERD = 48;

    /** From the chunk's middle, and out of sight of it. In blocks. */
    private static final int FAR = 160;

    /** From the chunk's western edge: the fixture's 4 chunks of view distance end in the middle of the herd. */
    private static final int BORDER = 56;

    /** In the void of the End, in the chunk that {@link IndependenceChecks} keeps loaded. */
    private static final Vec3 IN_THE_END = new Vec3(328.5, 72, 328.5);

    /** In a single tick. */
    private static final int LOOKS = 10;

    /** Ranges of vanilla's types, in blocks. */
    private static final int COD_RANGE = 64;
    private static final int COW_RANGE = 160;

    private static final double SAME_PLACE = 0.01;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ServerLevel end;
    private final IndependenceChecks independence;
    private final Vec3 middle;
    private final Vec3 far;
    private final Vec3 border;
    private final List<Mob> herd = new ArrayList<>();

    /** From {@link #begin} on. */
    private TestClient miner;
    private TestClient watcher;
    private ServerPlayer minerPlayer;
    private ServerPlayer watcherPlayer;
    private Vec3 minerHome = Vec3.ZERO;
    private Vec3 watcherHome = Vec3.ZERO;
    private GameType minerMode = GameType.SURVIVAL;
    private long minerMark;
    private long watcherMark;

    /** From {@link #connectVisitor} on. */
    private TestClient visitor;
    private ServerPlayerConnection visitorConnection;
    private long visitorMark;

    /** From before the miner's step. */
    private InterestProgress before = new InterestProgress(0, 0, 0);
    private Vec3 stepEnd = Vec3.ZERO;

    InterestChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the End");
        this.independence = independence;
        this.middle = Vec3.atBottomCenterOf(
                CHUNK.getBlockAt(MIDDLE, this.level.getMinY() + GROUND_LAYERS, MIDDLE));
        this.far = this.middle.add(0, 0, FAR);
        this.border = this.middle.subtract(MIDDLE + BORDER, 0, 0);
    }

    /** After all others that use the clients of {@link IndependenceChecks}, which it brings back. */
    void schedule(TickedChecks checks) {
        checks.then("interest: place the clients", this::begin);
        checks.await("interest: the clients are there and the chunk ticks", LIMIT, () ->
                isAt(this.miner, this.minerPlayer, this.middle) && isAt(this.watcher, this.watcherPlayer, this.far)
                        && this.level.isPositionEntityTicking(BlockPos.containing(this.middle)));
        checks.then("interest: add a herd", this::addHerd);
        checks.await("interest: only the client in the herd has it", LIMIT, () -> {
            this.compareAll();
            return this.herdSeenBy(this.miner) == HERD && this.herdSeenBy(this.watcher) == 0;
        });

        this.scheduleSettled(checks);
        this.scheduleBorder(checks);
        checks.then("interest: passengers change how far a vehicle is shown", this::followsPassengers);
        this.scheduleVisibility(checks);
        this.scheduleVisitor(checks);
        this.scheduleRemoval(checks);
    }

    /** The point of it all: a herd that a client has, or can't have, costs no tests. */
    private void scheduleSettled(TickedChecks checks) {
        checks.then("interest: many moves in a tick don't test the herd", () -> {
            InterestProgress start = this.progress();
            for (int i = 0; i < LOOKS; i++) {
                this.level.getChunkSource().move(this.minerPlayer);
                this.level.getChunkSource().move(this.watcherPlayer);
            }
            InterestProgress now = this.progress();
            check(now.looks() - start.looks() == 2 * LOOKS
                            && now.pairs() - start.pairs() == 2L * LOOKS * this.index().size(),
                    () -> "the moves didn't go through the index: from " + start + " to " + now);
            checkHerdLeftOut(start, now);
            this.compareAll();
        });

        // The same with a packet of the client, as it comes to the server in a game.
        checks.then("interest: the miner takes a step", () -> {
            this.before = this.progress();
            this.stepEnd = this.middle.add(1, 0, 0);
            this.miner.move(this.stepEnd, 0, 0, true);
        });
        checks.await("interest: the step didn't test the herd", LIMIT, () -> {
            this.miner.view().checkConnected();
            if (this.minerPlayer.position().distanceTo(this.stepEnd) > SAME_PLACE) {
                return false;
            }

            checkHerdLeftOut(this.before, this.progress());
            this.compareAll();
            return true;
        });
    }

    private static void checkHerdLeftOut(InterestProgress start, InterestProgress now) {
        long looks = now.looks() - start.looks();
        long leftOut = now.pairs() - start.pairs() - (now.asked() - start.asked());
        check(looks > 0 && leftOut >= looks * HERD,
                () -> "only " + leftOut + " pairs were left out in " + looks + " looks past " + HERD + " cows");
    }

    private void scheduleBorder(TickedChecks checks) {
        checks.then("interest: the miner goes to where the herd is half in sight", () ->
                this.teleport(this.minerPlayer, this.level, this.border));
        checks.await("interest: the miner keeps the near half", LIMIT, () -> {
            this.compareAll();
            return isAt(this.miner, this.minerPlayer, this.border) && this.hasWhatItShould(this.miner,
                    this.minerPlayer) && this.herdSeenBy(this.miner) > 0 && this.herdSeenBy(this.miner) < HERD;
        });

        // A teleport can arrive before the first batch of chunks. Until then the watcher can't see a cow moved there.
        Vec3 destination = this.far.add(2, 0, 0);
        BlockPos block = BlockPos.containing(destination);
        ChunkPos chunk = ChunkPos.containing(block);
        checks.await("interest: the watcher has the destination chunk", LIMIT, () ->
                this.level.isPositionEntityTicking(block)
                        && this.level.getChunkSource().chunkMap.isChunkTracked(this.watcherPlayer,
                                chunk.x(), chunk.z()));

        // One moves out of sight within its chunk, and one over to the watcher.
        checks.then("interest: two cows move", () -> {
            List<Mob> near = this.herd.stream()
                    .filter(cow -> this.shouldSee(this.minerPlayer, cow)).limit(2).toList();
            check(near.size() == 2, "the miner sees fewer than two cows");
            near.getFirst().setPos(this.middle.add(MIDDLE - 1, 0, 0));
            near.getLast().setPos(destination);
            this.compareAll();
            check(!this.shouldSee(this.minerPlayer, near.getFirst())
                            && this.shouldSee(this.watcherPlayer, near.getLast()),
                    "the cows did not move to the other side of the border");
        });
        checks.await("interest: the clients heard of it", LIMIT, () -> {
            this.compareAll();
            return this.hasWhatItShould(this.miner, this.minerPlayer)
                    && this.hasWhatItShould(this.watcher, this.watcherPlayer) && this.herdSeenBy(this.watcher) == 1;
        });
    }

    /** A rider counts for everything below it, and only as long as it rides. */
    private void followsPassengers() {
        Mob bottom = this.add(EntityTypes.COD, this.middle);
        Mob top = this.add(EntityTypes.COD, this.middle);
        Mob rider = this.add(EntityTypes.COW, this.middle);
        check(rangeOf(bottom) == COD_RANGE && rangeOf(rider) == COW_RANGE, "a type has another range in vanilla");

        check(top.startRiding(bottom, true, false) && rider.startRiding(top, true, false), "nobody rides");
        check(rangeOf(bottom) == COW_RANGE && rangeOf(top) == COW_RANGE, "the rider's range doesn't count");
        this.compareAll();

        rider.stopRiding();
        check(rangeOf(bottom) == COD_RANGE && rangeOf(top) == COD_RANGE, "the range of a former rider still counts");
        this.compareAll();
        List.of(rider, top, bottom).forEach(Entity::discard);
        check(((InterestedEntityAccess) bottom).vanadium$interest() == null, "a removed entity is in the index");
        this.compareAll();
    }

    /** What a player shows of themselves can change without a move of anybody. */
    private void scheduleVisibility(TickedChecks checks) {
        checks.then("interest: bring the clients together", () -> {
            // Once the watcher leaves, the distant cow's chunk can unload before the removal check.
            Mob distant = this.herd.stream().filter(cow -> this.shouldSee(this.watcherPlayer, cow))
                    .findFirst().orElseThrow();
            distant.setPos(this.middle.add(0, 0, MIDDLE - 1));
            this.teleport(this.minerPlayer, this.level, this.middle);
            this.teleport(this.watcherPlayer, this.level, this.middle.add(3, 0, 0));
        });
        checks.await("interest: they see each other", LIMIT, () -> {
            this.compareAll();
            return this.hasWhatItShould(this.miner, this.minerPlayer)
                    && this.hasWhatItShould(this.watcher, this.watcherPlayer)
                    && this.miner.view().entity(this.watcherPlayer.getId()) != null
                    && this.watcher.view().entity(this.minerPlayer.getId()) != null;
        });

        checks.then("interest: the miner becomes a spectator", () -> {
            this.minerMode = this.minerPlayer.gameMode.getGameModeForPlayer();
            check(this.minerPlayer.setGameMode(GameType.SPECTATOR), "the miner is a spectator already");
        });
        checks.await("interest: nobody sees the spectator, who sees the herd", LIMIT, () -> {
            this.compareAll();
            return this.watcher.view().entity(this.minerPlayer.getId()) == null
                    && this.hasWhatItShould(this.miner, this.minerPlayer) && this.herdSeenBy(this.miner) >= HERD - 1;
        });
        checks.then("interest: the miner is no spectator any more", () -> this.minerPlayer.setGameMode(this.minerMode));
        checks.await("interest: the miner is seen again", LIMIT, () -> {
            this.compareAll();
            return this.watcher.view().entity(this.minerPlayer.getId()) != null;
        });
    }

    /** Joining, changing the dimension both ways and leaving. */
    private void scheduleVisitor(TickedChecks checks) {
        checks.then("interest: a visitor joins", () -> this.visitor =
                TestClient.connect("Visitor", this.server.getPort(), this.server.registryAccess()));
        checks.await("interest: the visitor is in the game", LIMIT, () -> {
            this.visitor.view().checkConnected();
            return this.visitor.view().status() == ClientView.Status.READY;
        });
        checks.then("interest: the visitor goes to the herd", () -> {
            this.visitorConnection = this.visitorPlayer().connection;
            this.teleport(this.visitorPlayer(), this.level, this.middle);
        });
        this.awaitVisitor(checks);

        checks.then("interest: the visitor goes to the End", () -> {
            this.teleport(this.visitorPlayer(), this.end, IN_THE_END);
            this.checkVisitorForgotten();
        });
        checks.await("interest: the visitor is there, and nobody has them in the herd", LIMIT, () -> {
            this.compareAll();
            return isAt(this.visitor, this.visitorPlayer(), IN_THE_END) && this.herdSeenBy(this.visitor) == 0
                    && this.miner.view().entity(this.visitor.view().player()) == null;
        });
        checks.then("interest: the visitor comes back", () -> {
            this.visitorMark = this.visitor.view().mark();
            this.teleport(this.visitorPlayer(), this.level, this.middle);
        });
        this.awaitVisitor(checks);

        checks.then("interest: the visitor leaves", () -> {
            List<Integer> spawned = this.visitor.view().since(this.visitorMark, EntitySpawned.class).stream()
                    .map(EntitySpawned::entity).filter(this::isInHerd).toList();
            check(spawned.size() == Set.copyOf(spawned).size(), "the visitor got a cow twice");
            this.visitor.close();
        });
        checks.await("interest: the visitor is gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName("Visitor") == null
                        && this.miner.view().entity(this.visitor.view().player()) == null);
        checks.then("interest: nothing is left of the visitor", () -> {
            this.checkVisitorForgotten();
            this.compareAll();
        });
    }

    private void awaitVisitor(TickedChecks checks) {
        checks.await("interest: the visitor sees the herd and is seen", LIMIT, () -> {
            this.compareAll();
            return isAt(this.visitor, this.visitorPlayer(), this.middle) && this.herdSeenBy(this.visitor) == HERD
                    && this.hasWhatItShould(this.visitor, this.visitorPlayer())
                    && this.miner.view().entity(this.visitor.view().player()) != null;
        });
    }

    private void checkVisitorForgotten() {
        check(this.index().seenBy(this.visitorConnection).isEmpty(), "the index has clients that have left the level");
        for (Object tracker : this.trackers()) {
            check(!seenBy(tracker).contains(this.visitorConnection),
                    () -> entityOf(tracker) + " is shown to a client that has left the level");
        }
    }

    private void scheduleRemoval(TickedChecks checks) {
        checks.then("interest: remove the herd", () -> {
            int size = this.index().size();
            for (Mob cow : this.herd) {
                check(((InterestedEntityAccess) cow).vanadium$interest() != null,
                        () -> "untracked before removal " + cow);
            }
            this.herd.forEach(Entity::discard);
            check(this.index().size() == size - HERD, () -> "discarding " + HERD + " cows took the index from "
                    + size + " to " + this.index().size());
            this.compareAll();
        });
        checks.await("interest: the clients removed the herd", LIMIT, () ->
                this.herdSeenBy(this.miner) == 0 && this.herdSeenBy(this.watcher) == 0);
        checks.then("interest: bring the clients back", () -> {
            checkNothingStale(this.miner, this.minerMark);
            checkNothingStale(this.watcher, this.watcherMark);
            this.teleport(this.minerPlayer, this.level, this.minerHome);
            this.teleport(this.watcherPlayer, this.level, this.watcherHome);
        });
        checks.await("interest: the clients are back", LIMIT, () -> {
            this.compareAll();
            return isAt(this.miner, this.minerPlayer, this.minerHome)
                    && isAt(this.watcher, this.watcherPlayer, this.watcherHome);
        });
    }

    /** The server never spoke of a cow that the client didn't have, before its spawn or after its removal. */
    private void checkNothingStale(TestClient client, long mark) {
        UnknownEntity stale = client.view().find(mark, UnknownEntity.class, unknown -> this.isInHerd(unknown.entity()));
        check(stale == null, () -> "a client was told of a cow that it didn't have: " + stale);
    }

    private void begin() {
        this.miner = this.independence.clients().getFirst();
        this.watcher = this.independence.clients().getLast();
        this.minerPlayer = this.playerOf(this.miner);
        this.watcherPlayer = this.playerOf(this.watcher);
        this.minerHome = this.minerPlayer.position();
        this.watcherHome = this.watcherPlayer.position();
        this.minerMark = this.miner.view().mark();
        this.watcherMark = this.watcher.view().mark();
        this.teleport(this.minerPlayer, this.level, this.middle);
        this.teleport(this.watcherPlayer, this.level, this.far);
    }

    private ServerPlayer playerOf(TestClient client) {
        int id = client.view().player();
        return this.server.getPlayerList().getPlayers().stream().filter(player -> player.getId() == id)
                .findFirst().orElseThrow();
    }

    private ServerPlayer visitorPlayer() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName("Visitor"), "the visitor is gone");
    }

    private void teleport(ServerPlayer player, ServerLevel to, Vec3 spot) {
        check(player.teleportTo(to, spot.x, spot.y, spot.z, Set.of(), 0, 0, false), "a player was not placed");
    }

    private static boolean isAt(TestClient client, ServerPlayer player, Vec3 spot) {
        ClientView view = client.view();
        view.checkConnected();
        return view.status() == ClientView.Status.READY && player.position().distanceTo(spot) < SAME_PLACE
                && view.placement().position().distanceTo(spot) < SAME_PLACE;
    }

    /** All over the chunk, and none so near to its edge that it could leave it. */
    private void addHerd() {
        for (int i = 0; i < HERD; i++) {
            this.herd.add(this.add(EntityTypes.COW, this.middle.add(i % 8 * 1.75 - 6, 0, i / 8 * 2 - 5)));
        }
    }

    /** One that stays where it is put. */
    private Mob add(EntityType<? extends Mob> type, Vec3 spot) {
        Mob mob = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
        mob.snapTo(spot, 0, 0);
        mob.setNoAi(true);
        mob.setNoGravity(true);
        mob.setPersistenceRequired();
        check(this.level.addFreshEntity(mob), () -> mob + " was not added");
        return mob;
    }

    private boolean isInHerd(int id) {
        return this.herd.stream().anyMatch(cow -> cow.getId() == id);
    }

    private int herdSeenBy(TestClient client) {
        client.view().checkConnected();
        return (int) this.herd.stream().filter(cow -> client.view().entity(cow.getId()) != null).count();
    }

    /** Whether the client has the cows that its player should see, and no others. */
    private boolean hasWhatItShould(TestClient client, ServerPlayer player) {
        client.view().checkConnected();
        return this.herd.stream().allMatch(cow ->
                this.shouldSee(player, cow) == (client.view().entity(cow.getId()) != null));
    }

    /**
     * Has the server look at each player's surroundings as it does for a move, and compares every pair with the rule.
     * A player's chunks only follow a move after that look, so there is a second one.
     */
    private void compareAll() {
        List<ServerPlayer> players = List.copyOf(this.level.players());
        players.forEach(this.level.getChunkSource()::move);
        players.forEach(this.level.getChunkSource()::move);

        List<Object> trackers = this.trackers();
        check(this.index().size() == trackers.size(), "the index has other entities than vanilla");
        for (ServerPlayer player : players) {
            Set<InterestMember> counted = Set.copyOf(this.index().seenBy(player.connection));
            for (Object tracker : trackers) {
                Entity entity = entityOf(tracker);
                InterestMember member = ((InterestedEntityAccess) entity).vanadium$interest();
                check(member != null && member.tracker() == tracker,
                        () -> entity + " is tracked and not in the index");
                boolean isSeen = seenBy(tracker).contains(player.connection);
                check(isSeen == this.shouldSee(player, entity), () -> entity + (isSeen ? " is" : " isn't")
                        + " shown to " + player + ", which vanilla's rule contradicts");
                check(isSeen == counted.contains(member),
                        () -> "the index is wrong about " + player + " and " + entity);
            }
        }
    }

    /** Vanilla's rule, without anything that Vanadium keeps. */
    private boolean shouldSee(ServerPlayer player, Entity entity) {
        if (player == entity) {
            return false;
        }

        int chunks = entity.getType().clientTrackingRange();
        for (Entity passenger : entity.getIndirectPassengers()) {
            chunks = Math.max(chunks, passenger.getType().clientTrackingRange());
        }
        int range = this.server.getScaledTrackingDistance(SectionPos.sectionToBlockCoord(chunks));
        int viewDistance = Mth.clamp(player.requestedViewDistance(), ChunkMap.MIN_VIEW_DISTANCE,
                this.server.getPlayerList().getViewDistance());
        double visible = Math.min(range, SectionPos.sectionToBlockCoord(viewDistance));
        Vec3 distance = player.position().subtract(entity.position());
        return distance.horizontalDistanceSqr() <= visible * visible && entity.broadcastToPlayer(player)
                && this.level.getChunkSource().chunkMap.isChunkTracked(player, entity.chunkPosition().x(),
                entity.chunkPosition().z());
    }

    /** Vanilla's {@code ChunkMap.TrackedEntity}s, whose class is private. */
    private List<Object> trackers() {
        Map<Integer, Object> trackers = Reflection.get(Reflection.field(ChunkMap.class, "entityMap"),
                this.level.getChunkSource().chunkMap);
        return List.copyOf(trackers.values());
    }

    private static Entity entityOf(Object tracker) {
        return Reflection.get(Reflection.field(tracker.getClass(), "entity"), tracker);
    }

    private static Set<ServerPlayerConnection> seenBy(Object tracker) {
        return Reflection.get(Reflection.field(tracker.getClass(), "seenBy"), tracker);
    }

    private static int rangeOf(Entity entity) {
        return Objects.requireNonNull(((InterestedEntityAccess) entity).vanadium$interest(),
                () -> entity + " is not tracked").range();
    }

    private InterestIndex index() {
        return ChunkInterest.of(this.level).index();
    }

    private InterestProgress progress() {
        return ChunkInterest.of(this.level).progress();
    }
}
