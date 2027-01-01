package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.interest.ChunkInterest;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A player comes back to three cows and stands still before the first chunk is sent: the client only confirms the
 * teleport and the batches. Nothing looks at the player's surroundings after that, and still the cows in range have to
 * come, each once and after the batch with its chunk. Then the player leaves for the End and leaves the game with these
 * chunks outstanding, and nothing of them may be left.
 */
final class StationaryChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    private static final String NAME = "Stander";

    /** Out of sight of what the other checks build. The player stands in it, beside the first cow. */
    private static final ChunkPos PLACE = new ChunkPos(-90, -40);
    private static final int MIDDLE = 8;

    /** From the player, in blocks. */
    private static final int BESIDE = 4;

    /** From {@link #PLACE} along x. The fixture's view distance is 4 chunks. */
    private static final int IN_RANGE = 3;

    /** The client gets this chunk, but an entity in its middle is too far away. */
    private static final int OUT_OF_RANGE = 5;

    /** From the place, in blocks, with no chunk in view from both. */
    private static final int AWAY = 256;

    /** In the void of the End, in the chunk that {@link IndependenceChecks} keeps loaded. */
    private static final Vec3 IN_THE_END = new Vec3(328.5, 72, 328.5);

    /** What the client seems to ask for at first, so that the cows' chunks come in several batches. */
    private static final float FIRST_BATCH = 1;

    private static final double SAME_PLACE = 0.01;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final String TAP = "vanadium_stationary_checks";

    private static final Field CONNECTION = Reflection.field(ServerCommonPacketListenerImpl.class, "connection");

    /** Null once the client has confirmed its last teleport. */
    private static final Field UNCONFIRMED =
            Reflection.field(ServerGamePacketListenerImpl.class, "awaitingPositionFromClient");

    private static final Field UNACKNOWLEDGED = Reflection.field(PlayerChunkSender.class, "unacknowledgedBatches");

    /** How many batches may be unacknowledged. With 0 none is sent, until the next acknowledgement sets it again. */
    private static final Field MAX_UNACKNOWLEDGED =
            Reflection.field(PlayerChunkSender.class, "maxUnacknowledgedBatches");

    /**
     * An entity that the client was sent.
     *
     * @param place       its number among the chunks and entities that were sent
     * @param isInBatch   whether a batch of chunks had begun and not ended
     * @param hasMetadata whether that came with it
     */
    private record Spawn(int entity, int place, boolean isInBatch, boolean hasMetadata) {
    }

    /** Sees what is written to the player's connection. Its event loop writes it and the server thread reads it. */
    private static final class SpawnTap extends ChannelOutboundHandlerAdapter {
        private final Long2IntOpenHashMap chunkPlaces = new Long2IntOpenHashMap();
        private final List<Spawn> spawns = new ArrayList<>();
        private boolean isInBatch;
        private int written;

        private SpawnTap() {
            this.chunkPlaces.defaultReturnValue(-1);
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
            if (message instanceof Packet<?> packet) {
                this.note(packet);
            }
            super.write(context, message, promise);
        }

        private synchronized void note(Packet<?> packet) {
            switch (packet) {
                case ClientboundChunkBatchStartPacket _ -> this.isInBatch = true;
                case ClientboundChunkBatchFinishedPacket _ -> this.isInBatch = false;
                case ClientboundLevelChunkWithLightPacket chunk ->
                        this.chunkPlaces.put(ChunkPos.pack(chunk.x(), chunk.z()), this.written++);
                case ClientboundBundlePacket bundle -> this.noteSpawn(bundle);
                default -> {
                }
            }
        }

        /** Vanilla sends an entity in one bundle with all that belongs to it. */
        private void noteSpawn(ClientboundBundlePacket bundle) {
            ClientboundAddEntityPacket added = null;
            boolean hasMetadata = false;
            for (Packet<?> packet : bundle.subPackets()) {
                if (packet instanceof ClientboundAddEntityPacket spawn) {
                    added = spawn;
                } else if (packet instanceof ClientboundSetEntityDataPacket data) {
                    hasMetadata |= added != null && data.id() == added.getId();
                }
            }
            if (added != null) {
                this.spawns.add(new Spawn(added.getId(), this.written++, this.isInBatch, hasMetadata));
            }
        }

        private synchronized void clear() {
            this.chunkPlaces.clear();
            this.spawns.clear();
        }

        /** Of the last time it was sent. Negative if it wasn't. */
        private synchronized int placeOf(ChunkPos chunk) {
            return this.chunkPlaces.get(chunk.pack());
        }

        private synchronized List<Spawn> spawnsOf(Entity entity) {
            return this.spawns.stream().filter(spawn -> spawn.entity() == entity.getId()).toList();
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ServerLevel end;
    private final Vec3 place;
    private final SpawnTap tap = new SpawnTap();

    /** At {@link #PLACE}, {@link #IN_RANGE} and {@link #OUT_OF_RANGE}. */
    private final List<ChunkPos> chunks = List.of(PLACE, new ChunkPos(PLACE.x() + IN_RANGE, PLACE.z()),
            new ChunkPos(PLACE.x() + OUT_OF_RANGE, PLACE.z()));

    /** One in each of {@link #chunks}, in their order. Only the last is out of range. */
    private final List<Cow> herd = new ArrayList<>();

    /** From the first steps on. */
    private @Nullable TestClient client;
    private @Nullable ServerPlayer player;

    /** Of the client, from before its first look at the herd. */
    private long mark;

    /** The level's looks at the surroundings of any player, when the chunks were let go. */
    private long looks;

    StationaryChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the End");
        this.place = this.middleOf(PLACE);
    }

    /** While no other check moves a player in the Overworld. */
    void schedule(TickedChecks checks) {
        this.scheduleHerd(checks);
        this.scheduleReturn(checks);
        this.scheduleDimensionChange(checks);
        this.scheduleDisconnect(checks);
    }

    private void scheduleHerd(TickedChecks checks) {
        checks.then("stationary: connect a player", () -> {
            this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess());
            this.force(true);
        });
        checks.await("stationary: the player may act and the chunks tick", LIMIT, () ->
                this.view().status() == ClientView.Status.READY && this.chunks.stream().allMatch(chunk ->
                        this.level.isPositionEntityTicking(BlockPos.containing(this.middleOf(chunk)))));
        checks.then("stationary: add three cows and go there", () -> {
            this.player = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), NAME);
            this.mark = this.view().mark();
            Connection connection = Reflection.get(CONNECTION, this.player().connection);
            Channel channel = ((ConnectionChannelAccessor) connection).vanadium$channel();
            channel.pipeline().addLast(TAP, this.tap);
            this.chunks.forEach(this::addCow);
            this.teleport(this.level, this.place);
        });
    }

    /** What it is all about. */
    private void scheduleReturn(TickedChecks checks) {
        this.scheduleHeldReturn(checks, "return");
        checks.then("stationary, return: let the chunks go", () -> {
            this.looks = this.looks();
            this.letChunksGo();
        });
        checks.await("stationary, return: the cows in range come to a player who stands still", LIMIT, () -> {
            this.checkNoLook();
            return this.view().entity(this.herd.getFirst().getId()) != null
                    && this.view().entity(this.herd.get(1).getId()) != null && this.hasAllChunks();
        });
        checks.then("stationary, return: they came after their chunks, with their metadata", () -> {
            this.checkNoLook();
            this.checkSpawn(0);
            this.checkSpawn(1);
            this.checkOnlyInRange();

            // What the next move of the player does, which must not send them again.
            this.level.getChunkSource().move(this.player());
            this.checkOnlyInRange();
        });
    }

    /** The chunks that the player lacks are no longer theirs. */
    private void scheduleDimensionChange(TickedChecks checks) {
        this.scheduleHeldReturn(checks, "dimension");
        checks.then("stationary, dimension: go to the End in place of waiting", () -> {
            // All that was sent since the first return has arrived, as the client has lost the cows again.
            this.checkSpawn(0);
            this.checkSpawn(1);
            this.teleport(this.end, IN_THE_END);
            check(this.chunks.stream().noneMatch(chunk -> this.sender().isPending(chunk.pack())),
                    "the player still waits for chunks of the other level");
            this.letChunksGo();
        });
        checks.await("stationary, dimension: the player gets the End", LIMIT, () ->
                this.view().status() == ClientView.Status.READY && this.isSettledAt(IN_THE_END)
                        && this.tap.placeOf(ChunkPos.containing(BlockPos.containing(IN_THE_END))) >= 0);
        checks.then("stationary, dimension: no cow came along", () -> {
            check(this.herd.stream().allMatch(cow -> this.tap.spawnsOf(cow).isEmpty()),
                    "a player who left was sent a cow");
            this.checkForgotten();
        });
    }

    private void scheduleDisconnect(TickedChecks checks) {
        this.scheduleHeldReturn(checks, "disconnect");
        checks.then("stationary, disconnect: let the chunks go and leave at once", () -> {
            UnknownEntity stale = this.view().find(this.mark, UnknownEntity.class, unknown ->
                    this.herd.stream().anyMatch(cow -> cow.getId() == unknown.entity()));
            check(stale == null, () -> "the client was told of a cow that it didn't have: " + stale);
            this.letChunksGo();
            Objects.requireNonNull(this.client).close();
        });
        checks.await("stationary, disconnect: the player is gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(NAME) == null);
        checks.then("stationary, disconnect: nothing is left of the player", () -> {
            this.checkForgotten();
            this.herd.forEach(Entity::discard);
            this.force(false);
        });
    }

    /**
     * Has the player go away and come back, and holds all chunks until the server has dealt with everything that the
     * client has to say about it.
     */
    private void scheduleHeldReturn(TickedChecks checks, String part) {
        checks.await("stationary, " + part + ": hold the next batch when all are acknowledged", LIMIT, () -> {
            if (!this.isSettled() || Reflection.<Integer>get(UNACKNOWLEDGED, this.sender()) != 0
                    || !this.hasNoChunkPending()) {
                return false;
            }
            // A batch sent between the check and the hold would lift the hold when its acknowledgement comes in.
            Reflection.set(MAX_UNACKNOWLEDGED, this.sender(), 0);
            return true;
        });
        checks.then("stationary, " + part + ": go away", () ->
                this.teleport(this.level, this.place.add(0, 0, AWAY)));
        checks.await("stationary, " + part + ": the player has lost the cows", LIMIT, () ->
                this.isSettledAt(this.place.add(0, 0, AWAY)) && this.hasNoCow());
        checks.then("stationary, " + part + ": come back", () -> {
            check(Reflection.<Integer>get(MAX_UNACKNOWLEDGED, this.sender()) == 0, "the hold was lifted");
            this.teleport(this.level, this.place);
        });
        checks.await("stationary, " + part + ": the player stands there and lacks the chunks", LIMIT, () ->
                this.isSettledAt(this.place)
                        && this.chunks.stream().allMatch(chunk -> this.sender().isPending(chunk.pack())));
        checks.then("stationary, " + part + ": no cow came before its chunk", () -> {
            check(this.hasNoCow(), "the client has a cow without its chunk");
            this.checkForgotten();
        });
    }

    /** As if the client had acknowledged a batch. From here on it does so itself. */
    private void letChunksGo() {
        this.tap.clear();
        this.sender().onChunkBatchReceivedByClient(FIRST_BATCH);
    }

    private void checkNoLook() {
        check(this.looks() == this.looks,
                "something looked at a player's surroundings, which would hide a missing cow");
    }

    private void checkSpawn(int index) {
        List<Spawn> spawns = this.tap.spawnsOf(this.herd.get(index));
        check(spawns.size() == 1, () -> "cow " + index + " was not sent once: " + spawns);
        Spawn spawn = spawns.getFirst();
        int chunk = this.tap.placeOf(this.chunks.get(index));
        check(chunk >= 0 && chunk < spawn.place(), () -> "cow " + index + " was sent before its chunk");
        check(!spawn.isInBatch(), () -> "cow " + index + " was sent within a batch of chunks");
        check(spawn.hasMetadata(), () -> "cow " + index + " was sent without its metadata");
    }

    /** What the server thinks that the client has. */
    private void checkOnlyInRange() {
        List<Entity> seen = this.seenCows();
        check(seen.size() == 2 && !seen.contains(this.herd.getLast()),
                () -> "the player should see the two cows in range, and not " + seen);
        check(this.tap.spawnsOf(this.herd.getLast()).isEmpty(), "a cow out of range was sent");
    }

    private void checkForgotten() {
        List<Entity> seen = this.seenCows();
        check(seen.isEmpty(), () -> "the server shows cows to a client that lacks their chunks: " + seen);
    }

    private List<Entity> seenCows() {
        return ChunkInterest.of(this.level).index().seenBy(this.player().connection).stream()
                .map(member -> member.tracker().vanadium$entity()).filter(this.herd::contains).toList();
    }

    private long looks() {
        return ChunkInterest.of(this.level).progress().looks();
    }

    /** Whether the client has every chunk of {@link #chunks} since they were let go. */
    private boolean hasAllChunks() {
        return this.chunks.stream().allMatch(chunk -> this.tap.placeOf(chunk) >= 0);
    }

    private boolean hasNoChunkPending() {
        List<ChunkPos> pending = new ArrayList<>();
        this.player().getChunkTrackingView().forEach(chunk -> {
            if (this.sender().isPending(chunk.pack())) {
                pending.add(chunk);
            }
        });
        return pending.isEmpty();
    }

    private boolean hasNoCow() {
        return this.herd.stream().allMatch(cow -> this.view().entity(cow.getId()) == null);
    }

    /** Whether the server has heard all that the client says to a teleport, which includes the last move. */
    private boolean isSettled() {
        this.view().checkConnected();
        return Reflection.get(UNCONFIRMED, this.player().connection) == null;
    }

    private boolean isSettledAt(Vec3 spot) {
        return this.isSettled() && this.player().position().distanceTo(spot) < SAME_PLACE
                && this.view().placement().position().distanceTo(spot) < SAME_PLACE;
    }

    private void teleport(ServerLevel to, Vec3 spot) {
        check(this.player().teleportTo(to, spot.x, spot.y, spot.z, Set.of(), 0, 0, false),
                "the player was not teleported");
    }

    /** One that never moves: a cow in another section would be tested for all players. */
    private void addCow(ChunkPos chunk) {
        Cow cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        cow.snapTo(this.middleOf(chunk).add(0, 0, BESIDE), 0, 0);
        cow.setNoAi(true);
        cow.setNoGravity(true);
        cow.setPersistenceRequired();
        check(this.level.addFreshEntity(cow), "a cow was not added");
        this.herd.add(cow);
    }

    /** The cows have to stay loaded while the player is away: one that is loaded again is tested for all players. */
    private void force(boolean forced) {
        // Not setChunkForced, which waits for the chunk.
        this.chunks.forEach(chunk -> this.level.getChunkSource().updateChunkForced(chunk, forced));
    }

    private Vec3 middleOf(ChunkPos chunk) {
        return Vec3.atBottomCenterOf(chunk.getBlockAt(MIDDLE, this.level.getMinY() + GROUND_LAYERS, MIDDLE));
    }

    private PlayerChunkSender sender() {
        return this.player().connection.chunkSender;
    }

    private ServerPlayer player() {
        return Objects.requireNonNull(this.player, "the player has not joined");
    }

    private ClientView view() {
        return Objects.requireNonNull(this.client, "there is no client").view();
    }
}
