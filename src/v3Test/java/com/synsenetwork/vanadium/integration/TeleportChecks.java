package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.time.Duration;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A player confirms teleports before the connection's next tick. The server must not take the teleport for a move of
 * the player and correct it, and the player must not get any further in the tick than without the teleport.
 *
 * <p>Each step hands its packets to the live connection on the server thread, so no tick can come between them. It
 * ends with a teleport that it leaves to the client on the other end to confirm over TCP. The client also confirms the
 * ones before, whose numbers are out of date by then.
 */
final class TeleportChecks {
    private static final String NAME = "Teleported";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. Nothing else stands on the way between them, or a stride further. */
    private static final Vec3 START = new Vec3(24.5, 0, 72.5);
    private static final Vec3 FAR = new Vec3(48.5, 0, 72.5);
    private static final Vec3 ASIDE = new Vec3(24.5, 0, 80.5);

    /** West of {@link #START} and less than a {@link #STRIDE} away. */
    private static final BlockPos WALL = new BlockPos(17, 0, 72);

    /**
     * In blocks along x. Up to the fifth move in a tick, vanilla allows the square of the distance from where the tick
     * began to be 100 for each of them. Refused moves and confirmations count, too. So one stride is always allowed,
     * and two aren't before the fourth move.
     */
    private static final double STRIDE = 9.5;

    /** Too much after the second move in a tick, but not if the way to {@link #WALL} were taken off. */
    private static final double PAST_LIMIT = 17;

    /** More than any number of moves allows. */
    private static final double EXCESSIVE = 30;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final Field AWAITED_POSITION =
            Reflection.field(ServerGamePacketListenerImpl.class, "awaitingPositionFromClient");
    private static final Field LAST_TELEPORT =
            Reflection.field(ServerGamePacketListenerImpl.class, "awaitingTeleport");

    private final MinecraftServer server;
    private final ServerLevel level;
    private final int groundY;
    private final BlockPos wall;

    private TestClient client;

    /** From the login on, before the first tick of its connection. */
    private ServerPlayer player;

    /** The number of the teleport that is the client's to confirm. Any later one is a correction. */
    private int leftToClient;

    TeleportChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.wall = WALL.above(this.groundY);
    }

    void schedule(TickedChecks checks) {
        // At the end of vanilla's placeNewPlayer.
        ServerPlayerEvents.JOIN.register(joined -> {
            if (joined.level().getServer() == this.server && joined.getPlainTextName().equals(NAME)) {
                this.player = joined;
                this.confirmLogin();
            }
        });

        checks.then("teleports: connect a player", () ->
                this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("teleports: the login is confirmed without a correction", LIMIT, () -> {
            ClientView view = this.client.view();
            view.checkConnected();
            return view.status() == ClientView.Status.READY && this.isConfirmedByClient();
        });
        checks.then("teleports: bring the player to the start", this::returnToStart);
        checks.await("teleports: the terrain is there", LIMIT, () -> this.isAtStart()
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(START)))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(FAR))));

        this.scheduleTrial(checks, "one is confirmed in the same tick", this::confirmInSameTick);
        this.scheduleTrial(checks, "a confirmation from too far away is refused", this::confirmFromTooFar);
        this.scheduleTrial(checks, "an old confirmation counts for nothing", this::confirmOldOne);
        this.scheduleTrial(checks, "one gives back no distance", this::moveBeforeTeleport);
        this.scheduleTrial(checks, "a correction gives back no distance", this::moveBeforeCorrection);
        this.scheduleTrial(checks, "a wall gives no distance the other way", this::moveIntoWall);

        checks.then("teleports: disconnect the player", () -> this.client.close());
    }

    /** A step runs in a later tick than the one before it, so each trial has all of its tick's moves. */
    private void scheduleTrial(TickedChecks checks, String name, Runnable trial) {
        checks.then("teleports: " + name, () -> {
            trial.run();
            this.returnToStart();
        });
        checks.await("teleports: back at the start after '" + name + "'", LIMIT, this::isAtStart);
    }

    /** Without a start from the login on, vanilla measures this from the world's origin. */
    private void confirmLogin() {
        Vec3 spot = this.player.position();
        int login = this.lastTeleport();
        this.confirm(login, spot);
        this.checkPlaced(spot, login, true);

        // Before the first tick, too, the player gets no further than in any other.
        this.player.connection.teleport(spot.x, spot.y, spot.z, this.player.getYRot(), this.player.getXRot());
        this.confirm(login + 1, spot.add(EXCESSIVE, 0, 0));
        this.checkPlaced(spot, login + 2, false);
        this.leftToClient = login + 2;
    }

    private void confirmInSameTick() {
        Vec3 far = this.onGround(FAR);
        int teleport = this.teleport(far);
        this.confirm(teleport, far);
        this.checkPlaced(far, teleport, true);

        // The player walks on from there, as far as from anywhere else.
        Vec3 walked = far.add(STRIDE, 0, 0);
        this.move(walked);
        this.checkPlaced(walked, teleport, true);
        this.move(walked.add(EXCESSIVE, 0, 0));
        this.checkPlaced(walked, teleport + 1, false);
        this.confirm(teleport + 1, walked);
        this.checkPlaced(walked, teleport + 1, true);
    }

    private void confirmFromTooFar() {
        Vec3 far = this.onGround(FAR);
        int teleport = this.teleport(far);
        this.confirm(teleport, far.add(EXCESSIVE, 0, 0));
        this.checkPlaced(far, teleport + 1, false);
        this.confirm(teleport + 1, far);
        this.checkPlaced(far, teleport + 1, true);
    }

    private void confirmOldOne() {
        Vec3 aside = this.onGround(ASIDE);
        Vec3 far = this.onGround(FAR);
        int old = this.teleport(aside);
        int teleport = this.teleport(far);
        this.confirm(old, aside);
        this.checkPlaced(far, teleport, false);

        // Until the right one is confirmed the player can't move.
        this.move(far.add(STRIDE, 0, 0));
        this.checkPlaced(far, teleport, false);
        this.confirm(teleport, far);
        this.checkPlaced(far, teleport, true);
    }

    private void moveBeforeTeleport() {
        Vec3 walked = this.onGround(START).add(STRIDE, 0, 0);
        this.move(walked);
        this.checkPlaced(walked, this.leftToClient, true);

        Vec3 far = this.onGround(FAR);
        int teleport = this.teleport(far);
        this.confirm(teleport, far.add(STRIDE, 0, 0));
        this.checkPlaced(far, teleport + 1, false);
        this.confirm(teleport + 1, far);
        this.checkPlaced(far, teleport + 1, true);
    }

    /** The player asks for a correction with a move that has to be refused. */
    private void moveBeforeCorrection() {
        Vec3 walked = this.onGround(START).add(STRIDE, 0, 0);
        this.move(walked);
        this.move(walked.add(EXCESSIVE, 0, 0));
        int correction = this.leftToClient + 1;
        this.checkPlaced(walked, correction, false);

        this.confirm(correction, walked.add(STRIDE, 0, 0));
        this.checkPlaced(walked, correction + 1, false);
        this.confirm(correction + 1, walked);
        this.checkPlaced(walked, correction + 1, true);
    }

    /** Vanilla moves the player up to the wall before it finds that they wanted to go further, and puts them back. */
    private void moveIntoWall() {
        check(this.level.setBlockAndUpdate(this.wall, Blocks.STONE.defaultBlockState()), "the wall was not placed");
        Vec3 start = this.onGround(START);
        this.move(start.subtract(STRIDE, 0, 0));
        int correction = this.leftToClient + 1;
        this.checkPlaced(start, correction, false);

        this.confirm(correction, start.add(PAST_LIMIT, 0, 0));
        this.checkPlaced(start, correction + 1, false);
        this.confirm(correction + 1, start);
        this.checkPlaced(start, correction + 1, true);
        this.level.setBlockAndUpdate(this.wall, Blocks.AIR.defaultBlockState());
    }

    /**
     * With the method behind chorus fruit. Unlike the one behind commands, it leaves it to the connection to know that
     * the player hasn't walked there.
     *
     * @return the teleport's number
     */
    private int teleport(Vec3 to) {
        int before = this.lastTeleport();
        this.player.teleportTo(to.x, to.y, to.z);
        this.checkPlaced(to, before + 1, false);
        return before + 1;
    }

    private void returnToStart() {
        this.leftToClient = this.teleport(this.onGround(START));
    }

    private void confirm(int teleport, Vec3 at) {
        this.player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(teleport, at.x,
                at.y, at.z, this.player.getYRot(), this.player.getXRot()));
    }

    /** One client tick with a move. */
    private void move(Vec3 to) {
        this.player.connection.handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(to, this.player.getYRot(),
                this.player.getXRot(), true, false));
        this.player.connection.handleClientTickEnd(ServerboundClientTickEndPacket.INSTANCE);
    }

    /**
     * @param teleport  the number of the last teleport or correction that the server may have sent
     * @param confirmed whether the server must have taken a confirmation of it
     */
    private void checkPlaced(Vec3 spot, int teleport, boolean confirmed) {
        check(this.player.position().equals(spot), () ->
                "the player is at " + this.player.position() + " instead of " + spot);
        check(this.lastTeleport() == teleport, () ->
                "the server's last teleport is " + this.lastTeleport() + " instead of " + teleport);
        check(this.isConfirmed() == confirmed, () ->
                "teleport " + teleport + (confirmed ? " is not confirmed" : " is confirmed already"));
    }

    /** The client's own confirmation must not lead to a correction either. */
    private boolean isConfirmedByClient() {
        this.client.view().checkConnected();
        check(this.lastTeleport() == this.leftToClient, () -> "the server corrected the client "
                + (this.lastTeleport() - this.leftToClient) + " times");
        return this.isConfirmed();
    }

    private boolean isAtStart() {
        Vec3 start = this.onGround(START);
        return this.isConfirmedByClient() && this.player.position().equals(start)
                && this.client.view().placement().position().equals(start);
    }

    private boolean isConfirmed() {
        return Reflection.get(AWAITED_POSITION, this.player.connection) == null;
    }

    private int lastTeleport() {
        return Reflection.<Integer>get(LAST_TELEPORT, this.player.connection);
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }
}
