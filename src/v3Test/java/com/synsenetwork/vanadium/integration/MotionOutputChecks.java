package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A herd that both clients see, whose moves go past vanilla's encoder. Every cow has to end up where the level has it,
 * in both views: after all were pushed at once, after one client was full meanwhile, after vanilla took the herd back
 * while that client was full, and after a viewer went away and came back. Nobody may hear of a cow that they don't
 * have.
 */
final class MotionOutputChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, where {@link ContactChecks} had its cows. */
    private static final Vec3 HERD = new Vec3(66.5, 0, 2.5);
    private static final int COLUMNS = 2;
    private static final int ROWS = 6;

    /** In blocks. They never touch. */
    private static final double SPACING = 3.0;

    /** In view of the herd, but further away than {@link #IDLE_DISTANCE}. */
    private static final Vec3 READER = new Vec3(32.5, 0, 8.5);
    private static final Vec3 SLOW = new Vec3(32.5, 0, 14.5);

    /** Out of view of the herd. */
    private static final Vec3 AWAY = new Vec3(-70.5, 0, 14.5);

    /** Vanilla's distance to the nearest player from which a mob becomes idle, in blocks. */
    private static final double IDLE_DISTANCE = 32.0;

    /** An idle cow doesn't stroll, so nothing but pushes moves it. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    /** In blocks per tick, there and back by turns. */
    private static final Vec3 PUSH = new Vec3(0.2, 0, 0);

    /** What vanilla moves a cow by, in blocks. Short enough for a relative move. */
    private static final double VANILLA_MOVE = 0.5;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    private static final Duration LOADING_LIMIT = Duration.ofSeconds(60);
    private static final Duration TURN_LIMIT = Duration.ofSeconds(30);

    /** Less than the 15 s after which a client that reads nothing is disconnected, for all steps of a stall. */
    private static final Duration STALL_STEP_LIMIT = Duration.ofSeconds(3);

    /** Of the flags that Netty leaves to its users. Nobody else here uses any. */
    private static final int WRITABILITY_FLAG = 1;

    private static final String TAP = "vanadium_motion_tap";

    /** Counts the herd's absolute moves that are still packets when they come to vanilla's encoder. */
    private static final class EncoderTap extends ChannelOutboundHandlerAdapter {
        /** Network IDs. Set by the server thread. */
        private volatile Set<Integer> cows = Set.of();
        private final AtomicInteger moves = new AtomicInteger();

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (message instanceof ClientboundEntityPositionSyncPacket move && this.cows.contains(move.id())) {
                this.moves.incrementAndGet();
            }
            context.write(message, promise);
        }
    }

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final int groundY;
    private final List<Cow> herd = new ArrayList<>();
    private final EncoderTap tap = new EncoderTap();

    /** Where each cow was when {@link #push} moved it last, in the order of {@link #herd}. */
    private final List<Vec3> starts = new ArrayList<>();
    private Vec3 nextPush = PUSH;

    /** From the first step on: the one that always reads, and the one that is full at times. */
    private List<ClientView> views = List.of();

    /** The server's end of the slow client's connection, from the first step on. */
    private @Nullable Channel slowChannel;
    private ServerPlayer slowPlayer;

    /** What the clients are asked about came after these, in the order of {@link #views}. */
    private final long[] marks = new long[2];

    /** The same for the packets of {@link #awaitBarrier}. */
    private final long[] barriers = new long[2];

    MotionOutputChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
    }

    /** After the steps of {@link IndependenceChecks}, whose clients it uses. */
    void schedule(TickedChecks checks) {
        checks.then("place the viewers of a herd", this::placeViewers);
        checks.await("the viewers and the herd's place are ready", LOADING_LIMIT,
                this::isSceneReady);
        checks.then("add the herd", this::addHerd);
        checks.await("the herd has turns and is in view", TURN_LIMIT, () ->
                this.isPublished() && this.seenByAll(this::hasHerdInPlace));

        checks.then("push the herd", () -> {
            this.mark();
            this.tap.moves.set(0);
            this.push();
        });
        checks.await("both clients follow the herd", TURN_LIMIT, () -> this.seenByAll(this::followedPush));
        checks.then("vanilla's encoder saw none of it", () -> check(this.tap.moves.get() == 0,
                () -> "vanilla encoded " + this.tap.moves.get() + " moves itself"));

        this.scheduleStall(checks);
        this.scheduleHandback(checks);
        this.scheduleReturn(checks);

        checks.then("remove the herd", () -> {
            this.mark();
            this.push();
            this.herd.forEach(Cow::discard);
        });
        checks.await("nobody has the herd any more", TURN_LIMIT, () -> this.seenByAll(this::hasNoCow));
        this.awaitBarrier(checks, "after the herd's removal", TURN_LIMIT);
        checks.then("nobody heard of a cow they don't have", () -> {
            this.checkAllKnown();
            Channel channel = Objects.requireNonNull(this.slowChannel);
            channel.eventLoop().execute(() -> channel.pipeline().remove(this.tap));
        });
    }

    /** A full client gets no motion and holds up nobody, and afterwards gets only what is still true. */
    private void scheduleStall(TickedChecks checks) {
        this.stallSlowClient(checks, "during a push");
        checks.then("push the herd beside a full client", () -> {
            this.mark();
            this.push();
        });
        checks.await("the other client follows the herd", STALL_STEP_LIMIT, () -> this.followedPush(this.reader()));
        checks.then("the full client reads again", () -> {
            this.slow().checkConnected();
            check(this.findMove(this.slow(), _ -> true) == null, "a full client was sent motion");
            this.setSlowClientWritable(true);
        });
        checks.await("the client that was full has caught up", TURN_LIMIT, () -> this.followedPush(this.slow()));
    }

    /** Motion that still waits for a full client when vanilla takes over must not come after vanilla's moves. */
    private void scheduleHandback(TickedChecks checks) {
        this.stallSlowClient(checks, "before the handback");
        checks.then("push the herd before the handback", () -> {
            this.mark();
            this.push();
        });
        checks.await("the other client follows before the handback", STALL_STEP_LIMIT, () ->
                this.followedPush(this.reader()));
        checks.then("give the herd back to vanilla", () -> {
            for (Cow cow : this.herd) {
                cow.setDeltaMovement(Vec3.ZERO);
                cow.setNoAi(true);
            }
        });
        checks.await("vanilla has the herd", STALL_STEP_LIMIT, () -> !this.isAnyPublished());
        this.awaitBarrier(checks, "after the handback", STALL_STEP_LIMIT);
        checks.then("vanilla moves the herd", () -> {
            this.mark();
            this.herd.forEach(cow -> cow.setPos(cow.position().add(VANILLA_MOVE, 0, 0)));
        });
        // A relative move only ends there if the client counts from the same position as vanilla.
        checks.await("vanilla's relative moves end in the right place", STALL_STEP_LIMIT, () ->
                this.seenByAll(view -> this.hasHerdInPlace(view)
                        && this.findMove(view, move -> !move.absolute()) != null));
        checks.then("the client reads again after the handback", () -> this.setSlowClientWritable(true));
        this.awaitBarrier(checks, "after the client read again", TURN_LIMIT);
        checks.then("no motion came after the handback", () -> {
            for (ClientView view : this.views) {
                check(this.findMove(view, EntityMoved::absolute) == null, "a client got motion after the handback");
                check(this.hasHerdInPlace(view), "a client has a cow where neither vanilla nor its turns had it last");
            }
        });
    }

    /** A viewer that leaves hears of the herd no more, and one that comes gets it where it is by then. */
    private void scheduleReturn(TickedChecks checks) {
        checks.then("let the herd have turns again", () -> {
            this.mark();
            for (Cow cow : this.herd) {
                cow.setNoAi(false);
                cow.setNoActionTime(IDLE_TICKS);
            }
        });
        checks.await("the herd has turns again", TURN_LIMIT, this::isPublished);
        checks.then("a viewer leaves while the herd moves", () -> {
            this.push();
            this.place(this.independence.clients().getLast(), AWAY);
        });
        checks.await("the viewer has lost the herd", TURN_LIMIT, () ->
                this.hasNoCow(this.slow()) && this.followedPush(this.reader()));
        checks.then("the viewer comes back while the herd moves", () -> {
            this.checkAllKnown();
            this.mark();
            this.push();
            this.place(this.independence.clients().getLast(), SLOW);
        });
        // A playing client sends its position periodically. Minecraft checks for new pairings on that packet.
        checks.await("the viewer has the chunks again", LOADING_LIMIT, () -> {
            if (!isAt(this.slow(), this.onGround(SLOW))) {
                return false;
            }
            for (Cow cow : this.herd) {
                if (!this.level.getChunkSource().chunkMap.isChunkTracked(this.slowPlayer,
                        cow.chunkPosition().x(), cow.chunkPosition().z())) {
                    return false;
                }
            }
            return true;
        });
        checks.then("the returning viewer reports its position", () ->
                this.independence.clients().getLast().move(this.onGround(SLOW), 0, 0, true));
        checks.await("both clients have the herd in its place", LOADING_LIMIT, () ->
                this.hasHerdMoved() && this.seenByAll(this::hasHerdInPlace));
    }

    private void placeViewers() {
        List<TestClient> clients = this.independence.clients();
        check(clients.size() == this.marks.length, "the clients are not connected");
        this.views = clients.stream().map(TestClient::view).toList();
        this.place(clients.getFirst(), READER);
        this.slowPlayer = this.place(clients.getLast(), SLOW);

        Connection connection = Reflection.get(
                Reflection.field(ServerCommonPacketListenerImpl.class, "connection"), this.slowPlayer.connection);
        Channel channel = ((ConnectionChannelAccessor) connection).vanadium$channel();
        this.slowChannel = channel;
        // What the output writes was settled when play began, so a handler that comes later changes nothing.
        channel.eventLoop().execute(() -> channel.pipeline().addAfter(HandlerNames.ENCODER, TAP, this.tap));
    }

    private boolean isSceneReady() {
        return this.seenByAll(view -> view.status() == ClientView.Status.READY)
                && isAt(this.reader(), this.onGround(READER)) && isAt(this.slow(), this.onGround(SLOW))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.herdSpot(0, 0)))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.herdSpot(COLUMNS - 1, ROWS - 1)));
    }

    private ServerPlayer place(TestClient client, Vec3 spot) {
        int id = client.view().player();
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            if (player.getId() == id) {
                Vec3 to = this.onGround(spot);
                check(player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false), "a viewer stayed");
                return player;
            }
        }
        throw new AssertionError("a client has no player");
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private Vec3 herdSpot(int column, int row) {
        return this.onGround(HERD).add(column * SPACING, 0, row * SPACING);
    }

    private void addHerd() {
        for (int column = 0; column < COLUMNS; column++) {
            for (int row = 0; row < ROWS; row++) {
                Cow cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
                cow.snapTo(this.herdSpot(column, row), 0, 0);
                cow.setNoActionTime(IDLE_TICKS);
                check(this.level.getNearestPlayer(cow, IDLE_DISTANCE) == null, "a player keeps a cow from idling");
                check(this.level.addFreshEntity(cow), "a cow was not added");
                this.herd.add(cow);
            }
        }
        this.tap.cows = this.herd.stream().map(Cow::getId).collect(Collectors.toUnmodifiableSet());
    }

    private void push() {
        this.starts.clear();
        for (Cow cow : this.herd) {
            this.starts.add(cow.position());
            cow.push(this.nextPush);
        }
        this.nextPush = this.nextPush.reverse();
    }

    private boolean isPublished() {
        return this.herd.stream().allMatch(MotionOutputChecks::isPublished);
    }

    private boolean isAnyPublished() {
        return this.herd.stream().anyMatch(MotionOutputChecks::isPublished);
    }

    private static boolean isPublished(Cow cow) {
        return EntityMotion.of(cow).isPublished();
    }

    private boolean hasHerdMoved() {
        for (int i = 0; i < this.herd.size(); i++) {
            if (this.herd.get(i).position().distanceTo(this.starts.get(i)) < HeldMobTurn.MIN_MOVE) {
                return false;
            }
        }
        return true;
    }

    /** Whether the client has every cow where the level has it. */
    private boolean hasHerdInPlace(ClientView view) {
        for (Cow cow : this.herd) {
            KnownEntity known = view.entity(cow.getId());
            if (known == null || known.position().distanceTo(cow.position()) >= SAME_PLACE) {
                return false;
            }
        }
        return true;
    }

    private boolean followedPush(ClientView view) {
        view.checkConnected();
        return this.hasHerdMoved() && this.hasHerdInPlace(view);
    }

    private boolean hasNoCow(ClientView view) {
        for (Cow cow : this.herd) {
            if (view.entity(cow.getId()) != null) {
                return false;
            }
        }
        return true;
    }

    /** As if the client had stopped reading: vanilla's packets still get through, and the output's wait. */
    private void stallSlowClient(TickedChecks checks, String when) {
        checks.then("one client is full " + when, () -> this.setSlowClientWritable(false));
        // What was written before is ahead of this.
        this.awaitBarrier(checks, "with one client full " + when, STALL_STEP_LIMIT);
    }

    private void setSlowClientWritable(boolean writable) {
        Channel channel = Objects.requireNonNull(this.slowChannel);
        channel.eventLoop().execute(() -> {
            ChannelOutboundBuffer buffer = channel.unsafe().outboundBuffer();
            // Null once the channel is closed, which the clients report.
            if (buffer != null) {
                buffer.setUserDefinedWritability(WRITABILITY_FLAG, writable);
            }
        });
    }

    /** Afterwards the clients have got everything that was written for them before. */
    private void awaitBarrier(TickedChecks checks, String when, Duration limit) {
        checks.then("send a last packet " + when, () -> {
            for (int i = 0; i < this.barriers.length; i++) {
                this.barriers[i] = this.views.get(i).mark();
            }
            // Something that the server sends at no other time here: the velocity of the client's own player.
            for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
                player.connection.send(new ClientboundSetEntityMotionPacket(player.getId(), Vec3.ZERO));
            }
        });
        checks.await("the clients have the last packet " + when, limit, () -> this.seenByAll(view ->
                view.find(this.barriers[this.views.indexOf(view)], Observation.EntityMotion.class, motion ->
                        motion.entity() == view.player()) != null));
    }

    private void checkAllKnown() {
        for (ClientView view : this.views) {
            UnknownEntity unknown = view.find(this.markOf(view), UnknownEntity.class, packet ->
                    this.isCow(packet.entity()));
            check(unknown == null, () -> "a client doesn't have the cow of a " + unknown);
        }
    }

    /** The first such move of a cow since the mark, or null. */
    private @Nullable EntityMoved findMove(ClientView view, Predicate<EntityMoved> wanted) {
        return view.find(this.markOf(view), EntityMoved.class, move ->
                this.isCow(move.entity()) && wanted.test(move));
    }

    private boolean isCow(int entity) {
        for (Cow cow : this.herd) {
            if (cow.getId() == entity) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAt(ClientView view, Vec3 spot) {
        return view.placement().position().distanceTo(spot) < SAME_PLACE;
    }

    private ClientView reader() {
        return this.views.getFirst();
    }

    private ClientView slow() {
        return this.views.getLast();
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
}
