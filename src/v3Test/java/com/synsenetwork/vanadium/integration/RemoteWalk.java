package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.EntityTeleported;
import com.synsenetwork.vanadium.live.Observation.PlayerPlaced;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players on a platform in the End, for {@link IndependenceChecks}: one walks while a turn is held in
 * the Overworld, and the other has to see it. Owns their clients and the platform. Both players come back to where
 * they logged in before they leave, so that nothing of this stays in the End. Server thread.
 */
final class RemoteWalk {
    private static final String WALKER_NAME = "EndWalker";
    private static final String OBSERVER_NAME = "EndObserver";

    /**
     * In one chunk of the void between the End's islands. Far from the hopper there and from what other checks build,
     * and too far from the middle for the dragon's fight to notice the players.
     */
    private static final BlockPos PLATFORM_START = new BlockPos(-318, 80, 646);
    private static final BlockPos PLATFORM_END = new BlockPos(-308, 80, 650);

    private static final int STEPS = 8;

    /** In blocks. It adds up without rounding. */
    private static final double STEP = 0.25;

    /** On the platform. The observer stands out of the walker's way. */
    private static final Vec3 START = new Vec3(-315.5, 81, 648.5);
    private static final Vec3 DESTINATION = START.add(STEPS * STEP, 0, 0);
    private static final Vec3 OBSERVER = new Vec3(-308.5, 81, 648.5);

    /** More than the rounding of a client's positions, and less than a step. In blocks. */
    private static final double SAME_PLACE = 0.005;

    private static final Field CONNECTION = Reflection.field(ServerCommonPacketListenerImpl.class, "connection");

    private final MinecraftServer server;
    private final ServerLevel end;

    /** From {@link #connect} on. */
    private TestClient walker;
    private TestClient observer;
    private List<TestClient> clients = List.of();

    /** Where the two logged in, from {@link #enterEnd} on. */
    private Vec3 walkerHome = Vec3.ZERO;
    private Vec3 observerHome = Vec3.ZERO;

    /** What the clients are asked about came after these, from {@link #begin} on. */
    private long walkerMark;
    private long observerMark;

    RemoteWalk(MinecraftServer server, ServerLevel end) {
        this.server = server;
        this.end = end;
    }

    void connect() {
        this.walker = TestClient.connect(WALKER_NAME, this.server.getPort(), this.server.registryAccess());
        this.observer = TestClient.connect(OBSERVER_NAME, this.server.getPort(), this.server.registryAccess());
        this.clients = List.of(this.walker, this.observer);
    }

    /** Whether both may act, in whichever level. */
    boolean isConnected() {
        boolean ready = true;
        for (TestClient client : this.clients) {
            client.view().checkConnected();
            ready &= client.view().status() == ClientView.Status.READY;
        }
        return ready;
    }

    /** Nobody falls before the platform is there, because the clients have no gravity. */
    void enterEnd() {
        this.walkerHome = this.player(WALKER_NAME).position();
        this.observerHome = this.player(OBSERVER_NAME).position();
        this.place(WALKER_NAME, this.end, START);
        this.place(OBSERVER_NAME, this.end, OBSERVER);
    }

    /** Whether both are in the End, and the observer has the walker in view. */
    boolean isInPlace() {
        if (!this.isConnected() || !this.isAt(this.walker, WALKER_NAME, this.end, START)
                || !this.isAt(this.observer, OBSERVER_NAME, this.end, OBSERVER)) {
            return false;
        }

        KnownEntity seen = this.observer.view().entity(this.walker.view().player());
        return seen != null && seen.position().distanceTo(START) < SAME_PLACE
                && this.end.isPositionEntityTicking(PLATFORM_START);
    }

    /** Once the players have loaded the chunk. */
    void buildPlatform() {
        for (BlockPos pos : BlockPos.betweenClosed(PLATFORM_START, PLATFORM_END)) {
            check(this.end.getBlockState(pos).isAir(), () -> "the End has a block at " + pos);
        }
        this.fillPlatform(Blocks.END_STONE);
    }

    /** Sends the walk as a client does, with a packet per step. */
    void begin() {
        check(this.isInPlace(), "the players in the End are not where the walk begins");
        this.walkerMark = this.walker.view().mark();
        this.observerMark = this.observer.view().mark();
        for (int i = 1; i <= STEPS; i++) {
            this.walker.move(START.add(i * STEP, 0, 0), 0, 0, true);
        }
    }

    /** The level has the walker at the destination, and the observer was told of a move there. */
    boolean isSeen() {
        this.isConnected();
        check(this.walker.view().find(this.walkerMark, PlayerPlaced.class, _ -> true) == null,
                "the server corrected the walk in the End");

        // Only a walk counts, so the walker may not get anywhere else by a teleport.
        int id = this.walker.view().player();
        ClientView view = this.observer.view();
        check(view.find(this.observerMark, EntityTeleported.class, move -> move.entity() == id
                        && move.position().distanceTo(START) >= SAME_PLACE) == null,
                "the observer in the End saw a teleport instead of a walk");
        return this.player(WALKER_NAME).position().equals(DESTINATION)
                && view.find(this.observerMark, EntityMoved.class, move -> move.entity() == id
                && move.position().distanceTo(DESTINATION) < SAME_PLACE) != null;
    }

    /** Takes the platform away while its chunk is loaded, and sends both back to where they logged in. */
    void comeBack() {
        this.fillPlatform(Blocks.AIR);
        this.place(WALKER_NAME, this.server.overworld(), this.walkerHome);
        this.place(OBSERVER_NAME, this.server.overworld(), this.observerHome);
    }

    boolean isBack() {
        return this.isConnected() && this.isAt(this.walker, WALKER_NAME, this.server.overworld(), this.walkerHome)
                && this.isAt(this.observer, OBSERVER_NAME, this.server.overworld(), this.observerHome);
    }

    /** A second call does nothing. */
    void closeClients() {
        this.clients.forEach(TestClient::close);
    }

    /** Whether the server has neither player, which also holds before they join. */
    boolean isGone() {
        return this.server.getPlayerList().getPlayerByName(WALKER_NAME) == null
                && this.server.getPlayerList().getPlayerByName(OBSERVER_NAME) == null;
    }

    /** Whether this other client still has one of the two in view. */
    boolean isSeenBy(ClientView view) {
        return view.entity(this.walker.view().player()) != null || view.entity(this.observer.view().player()) != null;
    }

    /**
     * For a run that ends before the two have left. A server that stops has no more ticks in which it would notice a
     * closed connection, so this closes the server's end and has the players removed at once.
     */
    void removePlayers() {
        for (String name : List.of(WALKER_NAME, OBSERVER_NAME)) {
            ServerPlayer player = this.server.getPlayerList().getPlayerByName(name);
            if (player == null) {
                continue;
            }

            Connection connection = Reflection.get(CONNECTION, player.connection);
            connection.disconnect(Component.literal("The independence checks have ended"));
            connection.handleDisconnection();
        }
    }

    private void fillPlatform(Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(PLATFORM_START, PLATFORM_END)) {
            this.end.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    private ServerPlayer player(String name) {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(name), name);
    }

    private void place(String name, ServerLevel level, Vec3 spot) {
        check(this.player(name).teleportTo(level, spot.x, spot.y, spot.z, Set.of(), 0, 0, false),
                () -> name + " was not placed");
    }

    private boolean isAt(TestClient client, String name, ServerLevel level, Vec3 spot) {
        ServerPlayer player = this.player(name);
        return player.level() == level && player.position().distanceTo(spot) < SAME_PLACE
                && client.view().placement().position().distanceTo(spot) < SAME_PLACE;
    }
}
