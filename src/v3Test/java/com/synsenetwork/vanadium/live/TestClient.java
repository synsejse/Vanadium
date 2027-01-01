package com.synsenetwork.vanadium.live;

import com.synsenetwork.vanadium.live.ClientView.Status;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

/**
 * One player on a real TCP connection to an offline-mode server on this machine. It logs in and answers what a client
 * must answer, and otherwise does nothing by itself: no clock, gravity, walking or respawning. Each action here is one
 * client tick, closed by the packet for its end, and is on its way in the order of the calls. What comes back is in the
 * {@link #view}.
 *
 * <p>It owns its event loop, so a client that is stuck holds up no other. Any thread may call it, but
 * {@link #close} waits for that loop.
 */
public final class TestClient implements AutoCloseable {
    private static final long CLOSE_SECONDS = 10;

    /** From a block's centre to its face. */
    private static final double HALF_BLOCK = 0.5;

    private final ClientView view;
    private final ClientSession session;
    private final EventLoopGroup loop;
    private final ChannelFuture connecting;

    /** The last block action's number. Guarded by this. */
    private int sequence;

    private TestClient(String name, int port, RegistryAccess registries) {
        InetSocketAddress address = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
        this.view = new ClientView(name);
        this.session = new ClientSession(name, address, registries, this.view);
        this.loop = new MultiThreadIoEventLoopGroup(1,
                Thread.ofPlatform().daemon().name("Test client " + name).factory(), NioIoHandler.newFactory());
        this.connecting = new Bootstrap().group(this.loop).channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true).handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        TestClient.this.session.install(channel.pipeline());
                    }
                }).connect(address);
        this.connecting.addListener(result -> {
            if (!result.isSuccess()) {
                this.view.fail("could not connect to " + address, result.cause());
            }
        });
    }

    /**
     * Begins to connect and returns at once. {@link ClientView#awaitReady} waits until the player may act.
     *
     * @param name       the player's, of 16 characters at most
     * @param registries the server's
     */
    public static TestClient connect(String name, int port, RegistryAccess registries) {
        return new TestClient(name, port, registries);
    }

    public ClientView view() {
        return this.view;
    }

    /**
     * Goes straight to this position, which vanilla's server allows for up to 10 blocks. A refused move comes back as
     * {@link Observation.PlayerPlaced}.
     *
     * @param yaw   in degrees
     * @param pitch in degrees
     */
    public synchronized void move(Vec3 to, float yaw, float pitch, boolean onGround) {
        this.checkReady();
        this.run(() -> {
            this.view.moveOwnPlayer(new PositionMoveRotation(to, Vec3.ZERO, yaw, pitch));
            this.send(new ServerboundMovePlayerPacket.PosRot(to, yaw, pitch, onGround, false));
        });
    }

    /** Hits the entity with this network ID, as a click does: with the attack and the punch. */
    public synchronized void attack(int entity) {
        this.checkReady();
        this.run(() -> this.send(new ServerboundAttackPacket(entity), ServerboundPunchPacket.INSTANCE));
    }

    /** Swings the main hand at nothing. */
    public synchronized void punch() {
        this.checkReady();
        this.run(() -> this.send(ServerboundPunchPacket.INSTANCE));
    }

    /**
     * Begins to break a block, which ends it if it breaks at once.
     *
     * @return the number that {@link Observation.ActionsAcknowledged} reaches once the server has dealt with it
     */
    public int startBreaking(BlockPos block, Direction face) {
        return this.breakBlock(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, block, face);
    }

    /**
     * Says that the block is broken. The server checks whether enough time has passed since {@link #startBreaking}.
     *
     * @return as for {@link #startBreaking}
     */
    public int finishBreaking(BlockPos block, Direction face) {
        return this.breakBlock(ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, block, face);
    }

    /** Lets go of the block. As in vanilla's client this has no number, so nothing acknowledges it. */
    public synchronized void abortBreaking(BlockPos block) {
        this.checkReady();
        BlockPos at = block.immutable();
        this.run(() -> this.send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, at, Direction.DOWN)));
    }

    private synchronized int breakBlock(ServerboundPlayerActionPacket.Action action, BlockPos block, Direction face) {
        this.checkReady();
        ServerboundPlayerActionPacket packet =
                new ServerboundPlayerActionPacket(action, block, face, ++this.sequence);
        this.run(() -> this.send(packet));
        return packet.getSequence();
    }

    /**
     * Clicks the middle of a block's face with what is in the main hand: uses the block, or places one against it.
     *
     * @return as for {@link #startBreaking}
     */
    public synchronized int useItemOn(BlockPos block, Direction face) {
        this.checkReady();
        Vec3 click = Vec3.atCenterOf(block).relative(face, HALF_BLOCK);
        BlockHitResult hit = new BlockHitResult(click, face, block.immutable(), false);
        ServerboundUseItemOnPacket packet =
                new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, hit, ++this.sequence);
        this.run(() -> this.send(packet));
        return packet.sequence();
    }

    private void checkReady() {
        this.view.checkConnected();
        Status status = this.view.status();
        if (status != Status.READY) {
            throw new IllegalStateException("the client can't act while " + status);
        }
    }

    /** Runs an action on the event loop. What it throws ends the connection and is its failure. */
    private void run(Runnable action) {
        this.connecting.channel().eventLoop().execute(() -> {
            try {
                action.run();
            } catch (Throwable e) {
                this.connecting.channel().pipeline().fireExceptionCaught(e);
            }
        });
    }

    /** One client tick with these packets. Event loop. */
    private void send(Packet<?>... packets) {
        ChannelHandlerContext context = this.connecting.channel().pipeline().context(this.session);
        for (Packet<?> packet : packets) {
            this.session.send(context, packet);
        }
        this.session.send(context, ServerboundClientTickEndPacket.INSTANCE);
        context.flush();
    }

    /** Leaves the server, if still connected, and waits for the event loop to end. A second call does nothing. */
    @Override
    public void close() {
        this.view.enter(Status.CLOSED);
        this.loop.shutdownGracefully(0, CLOSE_SECONDS, TimeUnit.SECONDS);
        if (!this.loop.terminationFuture().awaitUninterruptibly(CLOSE_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the client's event loop did not end");
        }
    }
}
