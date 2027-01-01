package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.BlockChanged;
import com.synsenetwork.vanadium.live.Observation.EntityMotion;
import com.synsenetwork.vanadium.live.Observation.EntityRemoved;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Broadcasts of vanilla's that go past its encoder, among packets that don't. Both clients get all of them in the order
 * they were sent, whoever waits for a packet hears that it was written, and nobody hears of an entity after its
 * removal.
 */
final class PlayOutputChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, where {@link MotionOutputChecks} has its viewers. */
    private static final List<Vec3> VIEWERS = List.of(new Vec3(32.5, 0, 8.5), new Vec3(32.5, 0, 14.5));
    private static final Vec3 COW = new Vec3(36.5, 0, 11.5);

    /** More than one turn of the event loop writes. */
    private static final int MOTIONS = 1200;

    /** After so many motions comes a packet that somebody waits for, which takes vanilla's pipeline. */
    private static final int WAITED_FOR_INTERVAL = 100;

    /** In place of that packet in the order that a client saw. Motions count from 1. */
    private static final int WAITED_FOR = 0;

    private static final double SAME_PLACE = 0.01;
    private static final Duration LIMIT = Duration.ofSeconds(60);
    private static final String TAP = "vanadium_play_output_tap";

    /** Counts the cow's motions that are still packets when they come to vanilla's encoder. */
    private static final class EncoderTap extends ChannelOutboundHandlerAdapter {
        private final int cow;
        private final AtomicInteger motions;

        private EncoderTap(int cow, AtomicInteger motions) {
            this.cow = cow;
            this.motions = motions;
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (message instanceof ClientboundSetEntityMotionPacket motion && motion.id() == this.cow) {
                this.motions.incrementAndGet();
            }
            context.write(message, promise);
        }
    }

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final int groundY;

    /** A block that stays as it is. Its updates are the packets that somebody waits for. */
    private final BlockPos floor;

    /** From the first step on, in the order of {@link #VIEWERS}. */
    private final List<ClientView> views = new ArrayList<>();
    private final List<ServerPlayer> players = new ArrayList<>();
    private final long[] marks = new long[VIEWERS.size()];
    private Cow cow;

    /** Event loops add to these. */
    private final AtomicInteger encodedMotions = new AtomicInteger();
    private final AtomicInteger written = new AtomicInteger();

    PlayOutputChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.floor = BlockPos.containing(this.onGround(COW)).below();
    }

    /** After the steps of {@link IndependenceChecks}, whose clients it uses. */
    void schedule(TickedChecks checks) {
        checks.then("play output: place the viewers", this::placeViewers);
        checks.await("play output: the viewers and the cow's place are ready", LIMIT, () ->
                this.isSceneReady() && this.level.isPositionEntityTicking(this.floor));
        checks.then("play output: add a cow", this::addCow);
        checks.await("play output: both clients see the cow", LIMIT, () ->
                this.seenByAll(view -> view.entity(this.cow.getId()) != null));

        checks.then("play output: send broadcasts among other packets", () -> {
            this.tap();
            this.mark();
            this.broadcast();
        });
        int waitedFor = VIEWERS.size() * MOTIONS / WAITED_FOR_INTERVAL;
        checks.await("play output: everything arrives in order", LIMIT, () ->
                this.written.get() == waitedFor && this.seenByAll(this::hasAllInOrder));
        checks.then("play output: vanilla's encoder saw no broadcast", () -> check(this.encodedMotions.get() == 0,
                () -> "vanilla encoded " + this.encodedMotions.get() + " motions itself"));

        checks.then("play output: remove the cow behind its last motion", () -> {
            this.mark();
            this.sendMotion(1);
            this.cow.discard();
        });
        checks.await("play output: the clients have removed the cow", LIMIT, () -> this.seenByAll(view ->
                view.find(this.markOf(view), EntityRemoved.class, removed ->
                        removed.entity() == this.cow.getId()) != null));
        checks.then("play output: the last motion came before the removal", () -> {
            for (ClientView view : this.views) {
                check(view.find(this.markOf(view), EntityMotion.class, this::isCow) != null, "a motion was lost");
                check(view.find(this.markOf(view), UnknownEntity.class, unknown ->
                        unknown.entity() == this.cow.getId()) == null, "a client heard of a cow it doesn't have");
            }
            for (ServerPlayer player : this.players) {
                Channel channel = channelOf(player);
                channel.eventLoop().execute(() -> channel.pipeline().remove(TAP));
            }
        });
    }

    private void placeViewers() {
        List<TestClient> clients = this.independence.clients();
        check(clients.size() == VIEWERS.size(), "the clients are not connected");
        for (int i = 0; i < clients.size(); i++) {
            ClientView view = clients.get(i).view();
            ServerPlayer player = this.playerOf(view);
            Vec3 to = this.onGround(VIEWERS.get(i));
            check(player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false), "a viewer stayed");
            this.views.add(view);
            this.players.add(player);
        }
    }

    private ServerPlayer playerOf(ClientView view) {
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            if (player.getId() == view.player()) {
                return player;
            }
        }
        throw new AssertionError("a client has no player");
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private boolean isSceneReady() {
        return this.seenByAll(view -> view.status() == ClientView.Status.READY && view.placement().position()
                .distanceTo(this.onGround(VIEWERS.get(this.views.indexOf(view)))) < SAME_PLACE);
    }

    /** One that vanilla moves, and that nothing moves. */
    private void addCow() {
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(this.onGround(COW), 0, 0);
        this.cow.setNoAi(true);
        check(this.level.addFreshEntity(this.cow), "the cow was not added");
    }

    /** What the stream frames was settled when play began, so a handler that comes later changes nothing. */
    private void tap() {
        for (ServerPlayer player : this.players) {
            Channel channel = channelOf(player);
            EncoderTap tap = new EncoderTap(this.cow.getId(), this.encodedMotions);
            channel.eventLoop().execute(() -> channel.pipeline().addAfter(HandlerNames.ENCODER, TAP, tap));
        }
    }

    private static Channel channelOf(ServerPlayer player) {
        Connection connection = Reflection.get(
                Reflection.field(ServerCommonPacketListenerImpl.class, "connection"), player.connection);
        return ((ConnectionChannelAccessor) connection).vanadium$channel();
    }

    private void broadcast() {
        for (int number = 1; number <= MOTIONS; number++) {
            this.sendMotion(number);
            if (number % WAITED_FOR_INTERVAL != 0) {
                continue;
            }
            for (ServerPlayer player : this.players) {
                player.connection.send(new ClientboundBlockUpdatePacket(this.level, this.floor), future -> {
                    if (future.isSuccess()) {
                        this.written.incrementAndGet();
                    }
                });
            }
        }
    }

    private void sendMotion(int number) {
        ClientboundSetEntityMotionPacket motion =
                new ClientboundSetEntityMotionPacket(this.cow.getId(), new Vec3(0, number, 0));
        this.players.forEach(player -> player.connection.send(motion));
    }

    /** Fails for a wrong order, and is false while something is missing. */
    private boolean hasAllInOrder(ClientView view) {
        List<Integer> seen = new ArrayList<>();
        for (Observation observation : view.since(this.markOf(view), Observation.class)) {
            if (observation instanceof EntityMotion motion && this.isCow(motion)) {
                seen.add((int) Math.round(motion.movement().y));
            } else if (observation instanceof BlockChanged change && change.block().equals(this.floor)) {
                seen.add(WAITED_FOR);
            }
        }

        List<Integer> sent = new ArrayList<>();
        for (int number = 1; number <= MOTIONS; number++) {
            sent.add(number);
            if (number % WAITED_FOR_INTERVAL == 0) {
                sent.add(WAITED_FOR);
            }
        }
        check(seen.size() <= sent.size() && seen.equals(sent.subList(0, seen.size())), () ->
                "a client got the packets in another order: " + seen);
        return seen.size() == sent.size();
    }

    private boolean isCow(EntityMotion motion) {
        return motion.entity() == this.cow.getId();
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
