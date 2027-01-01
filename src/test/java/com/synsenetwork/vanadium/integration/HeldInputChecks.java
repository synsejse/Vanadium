package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.ping.ClientboundPongResponsePacket;
import net.minecraft.network.protocol.ping.ServerboundPingRequestPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A player in terrain that does not exist yet waits for it alone: the tick they arrive in neither waits for the chunk
 * nor ticks them, and what they do meanwhile happens once it is there.
 */
final class HeldInputChecks {
    private static final Vec3 ARRIVAL = new Vec3(70_008.5, 250, -70_007.5);
    private static final double STEP = 0.5;
    private static final double FLIGHT_STEP = 6;
    private static final int FLIGHT_TICKS = 30;

    /** Counts its ticks. */
    private static final class Player extends ServerPlayer {
        private int ticks;

        Player(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
            super(server, level, profile, information);
        }

        @Override
        public void doTick() {
            this.ticks++;
            super.doTick();
        }
    }

    private final ServerLevel level;
    private TestPlayer client;

    /** Where the client is. */
    private Vec3 position = Vec3.ZERO;

    /** The player's when they teleported. */
    private int ticks;
    private int waited;

    /** How often the server had placed the client when the flight began. */
    private long placements;
    private int flightTicks;

    HeldInputChecks(ServerLevel level) {
        this.level = level;
    }

    void schedule(TickedChecks checks) {
        checks.then("held input: a player joins", () -> {
            Vec3 spawn = Vec3.atBottomCenterOf(this.level.getRespawnData().pos().atY(200));
            this.client = TestPlayer.joinRecording(this.level, "Traveller", spawn, Player::new);
            this.player().setGameMode(GameType.CREATIVE);
        });

        checks.awaitAsync("held input: their client has loaded", 100, () ->
                this.player().connection.hasClientLoaded() && this.player().ticks > 0);
        this.scheduleArrival(checks);
        this.scheduleFlight(checks);
        checks.then("held input: clean up", () -> this.client.close());
    }

    private Player player() {
        return (Player) this.client.player();
    }

    private void scheduleArrival(TickedChecks checks) {
        checks.then("held input: they teleport to terrain that does not exist", () -> {
            this.position = ARRIVAL;
            check(!this.isThere(this.position), "the terrain at " + this.position + " exists");
            this.player().teleportTo(this.position.x, this.position.y, this.position.z);
            this.ticks = this.player().ticks;
            this.move(STEP);
            this.client.packets().clear();
            this.client.send(new ServerboundPingRequestPacket(0));
        });

        checks.awaitAsync("held input: they are there once it exists", 200, () -> {
            // At the end of the first tick only a server that waited for the chunk would have it.
            if (this.waited == 0) {
                check(!this.isThere(this.position), "the tick waited for the terrain");
                check(this.client.packets().stream().anyMatch(ClientboundPongResponsePacket.class::isInstance),
                        "their ping waited with them");
            }
            this.waited++;
            if (this.player().ticks == this.ticks) {
                check(this.player().position().equals(ARRIVAL),
                        "they moved to " + this.player().position() + " without terrain");
                this.move(STEP);
                return false;
            }

            check(this.isThere(this.position), "they ticked without terrain");
            return true;
        });

        checks.awaitAsync("held input: every step they took counts", 5, () ->
                this.player().position().equals(this.position));

        checks.then("held input: none was refused", () -> {
            // The client is placed once by the teleport.
            this.placements = this.client.placements();
            System.out.println("HELD_INPUT_CHECKS_PASSED waited=" + this.waited
                    + " steps=" + (int) ((this.position.x - ARRIVAL.x) / STEP));
        });
    }

    /** Faster than the terrain is made. */
    private void scheduleFlight(TickedChecks checks) {
        checks.awaitAsync("held input: they fly on into the unknown", FLIGHT_TICKS + 5, () -> {
            this.move(FLIGHT_STEP);
            this.flightTicks++;
            return this.flightTicks == FLIGHT_TICKS;
        });

        checks.awaitAsync("held input: they get where their client is", 400, () ->
                this.player().position().equals(this.position));

        checks.then("held input: no part of the flight was refused", () -> {
            long refused = this.client.placements() - this.placements;
            check(refused == 0, "the server put them back " + refused + " times");
        });
    }

    /** @param blocks to the east */
    private void move(double blocks) {
        this.position = this.position.add(blocks, 0, 0);
        this.client.send(new ServerboundMovePlayerPacket.Pos(this.position, false, false));
    }

    private boolean isThere(Vec3 position) {
        ChunkPos chunk = ChunkPos.containing(BlockPos.containing(position));
        return this.level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null;
    }
}
