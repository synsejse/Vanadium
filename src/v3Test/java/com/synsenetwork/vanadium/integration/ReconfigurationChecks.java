package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.Observation.BlockChanged;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import com.synsenetwork.vanadium.session.LivenessAccess;
import com.synsenetwork.vanadium.session.PlayLiveness;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.concurrent.Future;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The server takes a client on TCP from the game to the configuration and back, on one connection. The pings of the
 * first game end with it, although the answer to one is still on its way, and the second game has pings of its own.
 * Then the player breaks a flower.
 *
 * <p>The server thread stands still while the phases change and while the latency is measured, so no tick comes
 * between. The clock of the connection skips the 15 s between two pings, as in {@link LivenessChecks}.
 */
final class ReconfigurationChecks {
    private static final String NAME = "Reconfigured";
    private static final String TAP = "vanadium_reconfiguration_tap";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. The player reaches the flower, but doesn't pick its drop up. */
    private static final Vec3 SPOT = new Vec3(24.5, 0, 104.5);
    private static final BlockPos FLOWER = new BlockPos(24, 0, 107);

    /** Further than a drop gets from its block, in blocks. */
    private static final double DROP_DISTANCE = 4;

    /** Further than any deadline, where the clock stops. */
    private static final long TO_DEADLINE = Long.MAX_VALUE;

    /** How long the clock says that an answer was on its way. Short of the deadline for it. */
    private static final Duration TRIP = Duration.ofSeconds(4);

    /** For one packet or one task of the event loop, while the server thread stands still. */
    private static final Duration HOLD_LIMIT = Duration.ofSeconds(5);
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final Field CONNECTION = Reflection.field(ServerCommonPacketListenerImpl.class, "connection");

    /** The event loop's. Null while none is set. */
    private static final Field TIMER = Reflection.field(PlayLiveness.class, "timer");

    /**
     * Between vanilla's decoder and its listener. It keeps the answers to pings and the confirmation that the client
     * has left the game, until the server thread has them delivered. Its methods run on the event loop.
     */
    private static final class Tap extends ChannelDuplexHandler {
        /** Their numbers, in their order. */
        private final BlockingQueue<Long> pings = new LinkedBlockingQueue<>();
        private final BlockingQueue<Packet<?>> kept = new LinkedBlockingQueue<>();

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (message instanceof ClientboundKeepAlivePacket ping) {
                this.pings.add(ping.getId());
            }
            context.write(message, promise);
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            if (message instanceof ServerboundKeepAlivePacket
                    || message instanceof ServerboundConfigurationAcknowledgedPacket) {
                this.kept.add((Packet<?>) message);
            } else {
                context.fireChannelRead(message);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final Vec3 spot;
    private final BlockPos flower;

    private TestClient client;
    private Connection connection;
    private Channel channel;

    /** These belong to the game of the last {@link #tap}. */
    private PlayLiveness liveness;
    private Tap tap;

    /** What the first game measured, in milliseconds. */
    private int latency;

    /** What the client is asked about came after it. */
    private long mark;

    /** The number of the break. */
    private int sequence;

    ReconfigurationChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.spot = SPOT.add(0, groundY, 0);
        this.flower = FLOWER.above(groundY);
    }

    void schedule(TickedChecks checks) {
        checks.then("reconfiguration: connect a player", () ->
                this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("reconfiguration: the player may act", LIMIT, () -> this.isReady(this.player()));
        checks.then("reconfiguration: bring the player to their place", () -> check(this.onlinePlayer().teleportTo(
                this.level, this.spot.x, this.spot.y, this.spot.z, Set.of(), 0, 0, false),
                "the player was not placed"));
        checks.await("reconfiguration: the player is there", LIMIT, () ->
                this.isReady(this.player()) && this.onlinePlayer().position().equals(this.spot));
        checks.then("reconfiguration: plant a flower", () -> {
            check(this.level.getBlockState(this.flower).isAir(), () -> "something is left at " + this.flower);
            check(this.level.setBlockAndUpdate(this.flower, Blocks.POPPY.defaultBlockState()),
                    "the flower was not planted");
        });

        checks.then("reconfiguration: the first game measures the latency", () -> {
            this.connection = this.connectionOf(this.onlinePlayer());
            this.channel = ((ConnectionChannelAccessor) this.connection).vanadium$channel();
            this.tap();
            this.latency = this.measure();
        });
        checks.then("reconfiguration: leave the game with an answer on its way", this::leaveGame);
        checks.await("reconfiguration: the player is back in the game", LIMIT, () -> this.isReady(this.player()));
        checks.then("reconfiguration: the second game has pings of its own", this::checkSecondGame);

        checks.then("reconfiguration: break the flower", () -> {
            this.mark = this.client.view().mark();
            this.sequence = this.client.startBreaking(this.flower, Direction.UP);
        });
        checks.await("reconfiguration: the client knows that the flower is gone", LIMIT, this::isFlowerGone);
        checks.then("reconfiguration: disconnect the player", () -> {
            this.level.getEntitiesOfClass(ItemEntity.class, new AABB(this.flower).inflate(DROP_DISTANCE),
                    drop -> drop.getItem().is(Items.POPPY)).forEach(ItemEntity::discard);
            this.client.close();
        });
        checks.await("reconfiguration: the player has left", LIMIT, () -> this.player() == null);
    }

    private @Nullable ServerPlayer player() {
        return this.server.getPlayerList().getPlayerByName(NAME);
    }

    private ServerPlayer onlinePlayer() {
        return Objects.requireNonNull(this.player(), NAME);
    }

    private Connection connectionOf(ServerPlayer player) {
        return Reflection.get(CONNECTION, player.connection);
    }

    /** Whether the client is where the server has the player, and has the chunk around them. */
    private boolean isReady(@Nullable ServerPlayer player) {
        ClientView view = this.client.view();
        view.checkConnected();
        return player != null && view.status() == ClientView.Status.READY
                && view.placement().position().equals(player.position())
                && this.level.isPositionEntityTicking(player.blockPosition())
                && this.level.getChunkSource().chunkMap
                .getPlayers(ChunkPos.containing(player.blockPosition()), false).contains(player);
    }

    private void tap() {
        PlayLiveness former = this.liveness;
        this.liveness = Objects.requireNonNull(
                ((LivenessAccess) this.onlinePlayer().connection).vanadium$liveness(), "vanilla pings the player");
        check(this.liveness != former, "the second game got the pings of the first");

        Tap tap = new Tap();
        this.tap = tap;
        this.callWhileHeld(() -> this.channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, TAP, tap));
    }

    /** Pings the client and has its answer arrive after {@link #TRIP}. Returns the new latency in milliseconds. */
    private int measure() {
        ServerCommonPacketListenerImpl listener = this.onlinePlayer().connection;
        int before = listener.latency();
        Packet<?> answer = this.ping();
        this.liveness.skip(TRIP.toNanos());
        int measured = this.callWhileHeld(() -> {
            this.channel.pipeline().context(this.tap).fireChannelRead(answer);
            return listener.latency();
        });

        // Vanilla's average, of the time that was skipped and the little that really passed.
        long tripMillis = TRIP.toMillis();
        check(measured >= (before * 3 + tripMillis) / 4
                        && measured <= (before * 3 + tripMillis + 2 * HOLD_LIMIT.toMillis()) / 4,
                () -> "a latency of " + before + " ms became " + measured + " ms after an answer that took "
                        + tripMillis + " ms");
        return measured;
    }

    /** Skips to the next ping. Returns the client's answer, which the tap has kept. */
    private Packet<?> ping() {
        this.liveness.skip(TO_DEADLINE);
        long number = this.awaitWhileHeld(this.tap.pings, "ping");
        Packet<?> answer = this.awaitWhileHeld(this.tap.kept, "answer");
        check(answer instanceof ServerboundKeepAlivePacket alive && alive.getId() == number,
                () -> "the client did not answer the ping " + number + " but sent " + answer);
        return answer;
    }

    /**
     * The client has answered before it hears of the end of the game, and the server gets the answer after it has
     * ended the game. That must neither count nor cost the player the connection.
     */
    private void leaveGame() {
        Packet<?> lateAnswer = this.ping();
        check(this.timer() != null, "no timer waits for the answer");

        // Vanilla's own command leaves the client in the configuration. This goes on with it after the confirmation.
        ServerPlayNetworking.reconfigure(this.onlinePlayer().connection);
        check(this.player() == null, "the player is still in the game");
        Packet<?> confirmation = this.awaitWhileHeld(this.tap.kept, "confirmation");
        check(confirmation instanceof ServerboundConfigurationAcknowledgedPacket,
                () -> "the client did not confirm the end of the game but sent " + confirmation);
        check(this.client.view().status() == ClientView.Status.CONFIGURATION, "the client is not in its configuration");

        this.callWhileHeld(() -> {
            ChannelHandlerContext context = this.channel.pipeline().context(this.tap);
            context.fireChannelRead(lateAnswer);
            context.fireChannelRead(confirmation);
            // Before the next game, whose output looks for handlers that it doesn't know.
            return this.channel.pipeline().remove(this.tap);
        });

        // The server thread has to go on before the client can be back in the game.
        check(this.connection.getPacketListener() instanceof ServerConfigurationPacketListenerImpl configuration
                        && ((LivenessAccess) configuration).vanadium$liveness() == null
                        && configuration.latency() == this.latency,
                () -> "no configuration that vanilla pings with a latency of " + this.latency + " ms began, but "
                        + this.connection.getPacketListener());
        check(this.timer() == null, "the timer of the game goes on in the configuration");
        this.liveness.skip(TO_DEADLINE);
        check(this.timer() == null, "the game's pings went on in the configuration");
        check(this.channel.isOpen(), "the connection did not survive the end of the game");
    }

    private void checkSecondGame() {
        ServerPlayer player = this.onlinePlayer();
        check(this.connectionOf(player) == this.connection
                && ((ConnectionChannelAccessor) this.connection).vanadium$channel() == this.channel,
                "the player came back on another connection");
        check(this.client.view().player() == player.getId(), "the client has another player");
        check(player.position().equals(this.spot), () -> "the player came back at " + player.position());
        check(player.connection.latency() == this.latency, () -> "the latency of " + this.latency + " ms became "
                + player.connection.latency() + " ms without a ping");

        PlayLiveness former = this.liveness;
        this.tap();
        // What is left of the first game has no effect on the second.
        former.skip(TO_DEADLINE);
        this.measure();
        check(this.timer() != null, "the second game has no timer");
        check(this.tap.pings.isEmpty() && this.tap.kept.isEmpty(), "the client was pinged more than once");
        this.callWhileHeld(() -> this.channel.pipeline().remove(this.tap));
    }

    private boolean isFlowerGone() {
        ClientView view = this.client.view();
        view.checkConnected();
        return this.level.getBlockState(this.flower).isAir()
                && view.find(this.mark, ActionsAcknowledged.class, done -> done.sequence() >= this.sequence) != null
                && view.find(this.mark, BlockChanged.class, change ->
                change.block().equals(this.flower) && change.state().isAir()) != null;
    }

    /** What the last game's pings wait with, or null. Behind all that the event loop already has to do. */
    private @Nullable Object timer() {
        return this.callWhileHeld(() -> Reflection.get(TIMER, this.liveness));
    }

    /** Runs a task on the connection's event loop. On the server thread, which does nothing else meanwhile. */
    private <T> T callWhileHeld(Callable<T> task) {
        Future<T> result = this.channel.eventLoop().submit(task);
        check(result.awaitUninterruptibly(HOLD_LIMIT.toNanos(), TimeUnit.NANOSECONDS),
                "the event loop did not get to a task while the server thread stood still");
        if (!result.isSuccess()) {
            throw new AssertionError("a task of the event loop failed", result.cause());
        }
        return result.getNow();
    }

    /** On the server thread, which does nothing else meanwhile. */
    private <T> T awaitWhileHeld(BlockingQueue<T> events, String what) {
        try {
            T event = events.poll(HOLD_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
            check(event != null, () -> "no " + what + " while the server thread stood still");
            return event;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("the server thread was interrupted", e);
        }
    }
}
