package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.spawning.CountGate;
import com.synsenetwork.vanadium.spawning.PlayerCaps;
import com.synsenetwork.vanadium.spawning.SpawnCensus;
import com.synsenetwork.vanadium.spawning.SpawnCounts;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two packs of cows, one near both players and one far from them. The first takes the room of both, and the second only
 * counts for the level. Then the count is held on a worker while the near pack goes: the level's number falls at once,
 * the End gets its own count, and nothing may spawn here until the count is released. Nothing really spawns, as the
 * fixture's rule forbids it: the checks ask what natural spawning would be told.
 */
final class SpawningChecks {
    private static final MobCategory ANIMAL = MobCategory.CREATURE;

    /** As many as fill the room of a player. */
    private static final int PACK = ANIMAL.getMaxInstancesPerChunk();

    /** No player gets near it, and no other check uses it. */
    private static final ChunkPos DISTANT_CHUNK = new ChunkPos(-60, 70);

    /** In the End, in the chunk that {@link IndependenceChecks} keeps loaded. */
    private static final BlockPos IN_THE_END = new BlockPos(328, 80, 328);

    /** Above whatever the other checks have built, in blocks from the bottom of the level. */
    private static final int HEIGHT = 40;

    /** Vanilla's, in blocks, from a player to the middle of a chunk. */
    private static final double SPAWN_DISTANCE = 128;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_spawning_checks", "release");

    /** Holds the first count that begins, and lets all others pass. */
    private static final class HeldCount implements CountGate {
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void counting() {
            if (!this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held count was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held count was interrupted", e);
            }
        }
    }

    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final ServerLevel end;
    private final HeldCount hold = new HeldCount();
    private final List<Mob> nearPack = new ArrayList<>();
    private final List<Mob> distantPack = new ArrayList<>();

    /** From {@link #addPacks} on. */
    private ChunkPos nearChunk = ChunkPos.ZERO;

    /** From {@link #removeNearPack} on. */
    private @Nullable SpawnCensus heldCensus;
    private long endRevision;
    private @Nullable Mob endCow;

    /** Before the last step that changed it. */
    private int totalBefore;

    /** @param independence has the players */
    SpawningChecks(MinecraftServer server, IndependenceChecks independence) {
        this.independence = independence;
        this.level = server.overworld();
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the End");

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("spawning: load a distant chunk", () ->
                this.level.getChunkSource().updateChunkForced(DISTANT_CHUNK, true));
        checks.await("spawning: the distant chunk ticks entities", LIMIT, () ->
                this.level.isPositionEntityTicking(this.middleOf(DISTANT_CHUNK)));
        checks.then("spawning: add two packs", this::addPacks);
        checks.await("spawning: the near pack takes the room of both players", LIMIT, () ->
                this.isCensusRight() && !this.hasRoomNearPlayers());
        checks.then("spawning: the distant pack counts for nobody", () -> {
            for (ServerPlayer player : this.players()) {
                check(!isNear(player, DISTANT_CHUNK), "a player is near the distant pack");
            }
        });
        checks.await("spawning: vanilla's scan of the level finds as many", LIMIT, this::isStateRight);

        this.scheduleHeldCount(checks);
        this.schedulePersistence(checks);
        checks.then("spawning: remove the cows and let the chunk go", this::clear);
    }

    private void scheduleHeldCount(TickedChecks checks) {
        checks.then("held count: one more cow asks for a count", () -> {
            this.counts().setGate(this.hold);
            this.add(this.nearPack, this.nearChunk);
        });
        checks.await("held count: it is held", LIMIT, () -> this.hold.worker.get() != null);
        checks.then("held count: remove the near pack", this::removeNearPack);
        checks.await("held count: the End has its own count meanwhile", LIMIT, () -> {
            this.checkHeld();
            return SpawnCounts.of(this.end).progress().revision() > this.endRevision;
        });
        // The server ticks on for that, or it would never get there.
        checks.await("held count: nothing may spawn once it has taken too long", LIMIT, () -> {
            this.checkHeld();
            return this.counts().progress().paused();
        });
        checks.then("held count: release it", () -> {
            this.checkHeld();
            this.hold.released.countDown();
        });
        checks.await("held count: the room of the near pack is free again", LIMIT, () ->
                !this.counts().progress().paused() && this.isCensusRight()
                        && this.hasRoomNearPlayers() == this.expectRoomNearPlayers());
        checks.await("held count: vanilla's scan finds as many", LIMIT, this::isStateRight);
    }

    /** No callback tells of it, so it takes until somebody looks at the cow again. */
    private void schedulePersistence(TickedChecks checks) {
        checks.then("spawning: a distant cow becomes persistent", () -> {
            this.totalBefore = this.counts().total(ANIMAL);
            this.distantPack.getFirst().setPersistenceRequired();
        });
        checks.await("spawning: it doesn't count any more", LIMIT, () ->
                this.counts().total(ANIMAL) < this.totalBefore && this.isStateRight());
    }

    private void addPacks() {
        List<ServerPlayer> players = this.players();
        this.nearChunk = players.getFirst().chunkPosition();
        for (ServerPlayer player : players) {
            check(isNear(player, this.nearChunk), "the players are too far from each other to share a pack");
        }

        int before = this.counts().total(ANIMAL);
        for (int i = 0; i < PACK; i++) {
            this.add(this.nearPack, this.nearChunk);
            this.add(this.distantPack, DISTANT_CHUNK);
        }
        check(this.counts().total(ANIMAL) == before + 2 * PACK, "the level's number lacks new cows");
    }

    private void removeNearPack() {
        this.checkHeldTurn();
        this.heldCensus = this.counts().census();
        int before = this.counts().total(ANIMAL);
        int gone = this.nearPack.size();
        this.nearPack.forEach(Entity::discard);
        this.nearPack.clear();
        check(this.counts().total(ANIMAL) == before - gone, "the level's number has cows that are gone");

        this.endRevision = SpawnCounts.of(this.end).progress().revision();
        this.endCow = createCow(this.end, IN_THE_END);
        check(this.end.addFreshEntity(this.endCow), "the cow in the End was not added");
    }

    /** A cow that has gone gives no room before a count says so. */
    private void checkHeld() {
        this.checkHeldTurn();
        check(this.counts().census() == this.heldCensus, "there is a new census while the count is held");
        check(!this.hasRoomNearPlayers(), "the old census has room for more");
    }

    private void checkHeldTurn() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == this.hold.worker.get()),
                "the count is not held in a turn");
    }

    /** Whether the newest census has the same numbers as a scan. It can be behind a mob that walks. */
    private boolean isCensusRight() {
        for (ServerPlayer player : this.players()) {
            if (this.caps().count(player.getUUID(), ANIMAL) != this.countNear(player)) {
                return false;
            }
        }
        return true;
    }

    /** Whether the state of the last tick has the numbers that vanilla's own method finds. */
    private boolean isStateRight() {
        NaturalSpawner.SpawnState state = this.level.getChunkSource().getLastSpawnState();
        if (state == null) {
            return false;
        }
        Object2IntMap<MobCategory> expected = NaturalSpawner.createState(state.getSpawnableChunkCount(), this.level,
                (chunk, output) -> {
                    LevelChunk loaded = this.level.getChunkSource()
                            .getChunkNow(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
                    if (loaded != null) {
                        output.accept(loaded);
                    }
                }, new LocalMobCapCalculator(this.level.getChunkSource().chunkMap)).getMobCategoryCounts();
        return state.getMobCategoryCounts().equals(expected);
    }

    private boolean hasRoomNearPlayers() {
        return this.caps().hasRoom(ANIMAL, this.nearChunk.x(), this.nearChunk.z());
    }

    private boolean expectRoomNearPlayers() {
        return this.players().stream().anyMatch(player ->
                isNear(player, this.nearChunk) && this.countNear(player) < PACK);
    }

    private int countNear(ServerPlayer player) {
        int count = 0;
        for (Entity entity : this.level.getAllEntities()) {
            if (entity instanceof Mob mob && mob.getType().getCategory() == ANIMAL && !mob.isPersistenceRequired()
                    && !mob.requiresCustomPersistence() && isNear(player, mob.chunkPosition())) {
                count++;
            }
        }
        return count;
    }

    private static boolean isNear(ServerPlayer player, ChunkPos chunk) {
        double x = SectionPos.sectionToBlockCoord(chunk.x(), 8) - player.getX();
        double z = SectionPos.sectionToBlockCoord(chunk.z(), 8) - player.getZ();
        return x * x + z * z < SPAWN_DISTANCE * SPAWN_DISTANCE;
    }

    private List<ServerPlayer> players() {
        this.independence.clients().forEach(client -> client.view().checkConnected());
        List<ServerPlayer> players = this.level.players().stream().filter(player -> !player.isSpectator()).toList();
        check(players.size() >= 2, () -> "there are " + players.size() + " players instead of two");
        return players;
    }

    private void add(List<Mob> pack, ChunkPos chunk) {
        Mob cow = createCow(this.level, this.middleOf(chunk));
        pack.add(cow);
        check(this.level.addFreshEntity(cow), "a cow was not added");
    }

    /** It hangs in the air and stays in its chunk. */
    private static Mob createCow(ServerLevel level, BlockPos pos) {
        Mob cow = Objects.requireNonNull(EntityTypes.COW.create(level, EntitySpawnReason.COMMAND));
        cow.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0, 0);
        cow.setNoAi(true);
        cow.setNoGravity(true);
        return cow;
    }

    private BlockPos middleOf(ChunkPos chunk) {
        return chunk.getMiddleBlockPosition(this.level.getMinY() + HEIGHT);
    }

    private void clear() {
        this.counts().setGate(CountGate.OPEN);
        this.distantPack.forEach(Entity::discard);
        Objects.requireNonNull(this.endCow).discard();
        this.level.getChunkSource().updateChunkForced(DISTANT_CHUNK, false);
    }

    private PlayerCaps caps() {
        return Objects.requireNonNull(this.counts().census(), "the mobs were never counted").caps();
    }

    private SpawnCounts counts() {
        return Objects.requireNonNull(SpawnCounts.of(this.level), "Vanadium does not count the level's mobs");
    }
}
