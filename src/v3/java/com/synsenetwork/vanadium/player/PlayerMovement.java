package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPriority;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lets the moves of one connection's player be checked against the blocks in turns of their own. The event loop hands
 * each move to {@link PlayerMoves} as it arrives. Vanilla still handles the packet after every action that was sent
 * before it, and with all of its checks of speed, teleports, flight and falls. It does so once the turn is done with
 * the move, or when the tick's queue gets there, whichever is first. Only where it would search the blocks, for what
 * stops the player, what holds them and what fluid they are in, it gets the turn's answer, if the player and the
 * terrain are still as the turn had them. Otherwise, or if there is none yet, it searches itself. Nobody waits for an
 * answer.
 *
 * <p>So the live player stays the authority on where they are. One per connection in the play phase, across respawns
 * and travel, closed when the player leaves. Server thread, except where it says otherwise.
 */
public final class PlayerMovement {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Terrain so far around a player is asked for before a move needs it, in blocks. */
    private static final double PREPARED_DISTANCE = 2.0;

    /** Made once the registries are complete. */
    private static final WalkedBlocks BLOCKS = WalkedBlocks.ofRegisteredBlocks();

    private final MinecraftServer server;
    private final Plan turnPlan;
    private final Plan hostPlan;
    private final PlayerMoves moves;

    /** Null if the pool had no room, which closes this from the start. */
    private final @Nullable TurnHandle handle;

    private final LongAdder applied = new LongAdder();
    private final LongAdder unanswered = new LongAdder();
    private final LongAdder stale = new LongAdder();
    private final LongAdder obstructed = new LongAdder();
    private final LongAdder corrected = new LongAdder();
    private final LongAdder supported = new LongAdder();
    private final LongAdder dry = new LongAdder();
    private final LongAdder undisturbed = new LongAdder();

    /** The event loop's: the last move that arrived. */
    private long lastSequence;

    private boolean closed;

    /** Whose life it is, and in which level. Null before the first. */
    private @Nullable ServerPlayer player;
    private @Nullable WorldSimulation simulation;
    private long life;

    /** The level's terrain as it is now. */
    private @Nullable TerrainView hostTerrain;
    private @Nullable TerrainView turnTerrain;

    /** What the turns go on from, or null while vanilla has to do everything. */
    private @Nullable MoveBase base;

    /** The player's box if all is as the turns assume. Only counts with a {@link #base}. */
    private @Nullable AABB expectedBox;
    private long handled;

    /** The move whose packet vanilla is handling, and how far that has got. */
    private @Nullable PlayerMove handling;
    private @Nullable SolvedMove usedAnswer;

    /** Whether the move has set something off since the entities nearby were looked at for {@link #usedAnswer}. */
    private boolean disturbed;

    private PlayerMovement(VanadiumServer server, ServerPlayer player, ReadyMoves readyMoves) {
        this.server = server.server();
        this.turnPlan = server.publications().newPlan();
        this.hostPlan = server.publications().newPlan();
        this.moves = new PlayerMoves(player.getUUID(), this.turnPlan, BLOCKS, readyMoves);
        int home = Math.floorMod(player.getUUID().hashCode(), server.turns().workerCount());
        this.handle = server.turns().admit(TurnPriority.PLAYER, home, this.moves);
        this.closed = this.handle == null;
    }

    /**
     * Null if there is nothing to simulate the player with, now or any more.
     *
     * @param readyMoves of the player's connection
     */
    public static @Nullable PlayerMovement open(ServerPlayer player, ReadyMoves readyMoves) {
        VanadiumServer server = VanadiumServer.instance();
        if (server == null || server.turns().isClosed() || player.isRemoved()
                || WorldSimulation.of(player.level()) == null) {
            return null;
        }

        PlayerMovement movement = new PlayerMovement(server, player, readyMoves);
        if (movement.closed) {
            LOGGER.warn("There is no room for Vanadium to check the moves of {}: Minecraft does that itself",
                    player.getPlainTextName());
        }
        return movement;
    }

    /** That of the player's connection, or null. Any thread that may read the player's connection. */
    public static @Nullable PlayerMovement of(ServerPlayer player) {
        return player.connection == null ? null : ((PlayerMovementAccess) player.connection).vanadium$movement();
    }

    /** Any thread. */
    public boolean isServerThread() {
        return this.server.isSameThread();
    }

    /** For tests: every move that is worked out from now on passes this gate. Any thread. */
    public void setGate(MoveGate gate) {
        this.moves.setGate(gate);
    }

    /** Event loop, before vanilla queues the packet. */
    public void receive(ServerboundMovePlayerPacket packet) {
        ((PlayerMoveAccess) packet).vanadium$setMove(PlayerMove.of(++this.lastSequence, packet));
    }

    /**
     * Event loop, once vanilla has queued the packet. A turn that was done before that would announce a move that the
     * server thread can't find yet.
     */
    public void submit(ServerboundMovePlayerPacket packet) {
        this.moves.submit(Objects.requireNonNull(((PlayerMoveAccess) packet).vanadium$move()));
        if (this.handle != null) {
            this.handle.signal();
        }
    }

    /** Whether a turn is done with a move that the live player has still to make. */
    public boolean hasReadyMove() {
        return !this.closed && this.base != null && this.moves.ready() > this.handled;
    }

    /** After each tick of the connection, which may have put the player elsewhere or changed their pose. */
    public void tick(ServerPlayer player) {
        this.follow(player);
        if (this.base != null && this.simulation != null) {
            this.simulation.columns().prepare(player.getBoundingBox().inflate(PREPARED_DISTANCE));
        }
    }

    /** Before vanilla handles a move. {@link #end} has to follow. */
    public void begin(ServerPlayer player, ServerboundMovePlayerPacket packet) {
        // An action that was sent before this move may have moved the player.
        this.follow(player);
        this.handling = this.closed ? null : ((PlayerMoveAccess) packet).vanadium$move();
    }

    /**
     * In place of vanilla's {@code Entity.collide}: how far the player gets, or null if vanilla has to find out.
     */
    public @Nullable Vec3 displacement(ServerPlayer player, Vec3 movement) {
        if (this.base == null || this.handling == null || this.handling.position() == null || this.usedAnswer != null) {
            return null;
        }

        SolvedMove answer = this.handling.answer();
        if (answer == null) {
            this.unanswered.increment();
            return null;
        }
        AABB box = player.getBoundingBox();
        if (!answer.answers(this.life, box, movement, player.maxUpStep()) || !this.isCurrent(player, answer)) {
            this.stale.increment();
            return null;
        }
        ServerLevel level = player.level();
        AABB reach = box.expandTowards(movement).expandTowards(0.0, player.maxUpStep(), 0.0);
        if (level.getWorldBorder().isInsideCloseToBorder(player, reach)
                || !level.getEntityCollisions(player, reach).isEmpty()) {
            this.obstructed.increment();
            return null;
        }

        this.usedAnswer = answer;
        this.disturbed = movement.y != 0.0 || !answer.displacement().equals(movement);
        return answer.displacement();
    }

    /**
     * In place of vanilla's {@code isEntityCollidingWithAnythingNew}: true if the player collides with nothing at all
     * there, and false if vanilla has to find out. Steps have had their effects on blocks by then.
     */
    public boolean isTargetFree(ServerPlayer player, double x, double y, double z) {
        SolvedMove answer = this.usedAnswer;
        AABB target = answer == null ? null : answer.target();
        if (target == null || answer.to().x != x || answer.to().y != y || answer.to().z != z
                || !this.isCurrent(player, answer)) {
            return false;
        }
        // Effects of the move itself may change the player's pose. Only skip the block search for a box
        // the turn checked in full, including the margin vanilla ignores at the destination.
        AABB current = player.getBoundingBox().move(x - player.getX(), y - player.getY(), z - player.getZ())
                .deflate(1.0E-5F);
        if (current.minX < target.minX || current.minY < target.minY || current.minZ < target.minZ
                || current.maxX > target.maxX || current.maxY > target.maxY || current.maxZ > target.maxZ) {
            return false;
        }

        // For an unclipped horizontal walk the first search covered this box. A landing, collision response
        // or footstep can have other effects, so check the entities again in those cases.
        if (!this.disturbed) {
            this.undisturbed.increment();
            return true;
        }
        return player.level().getEntityCollisions(player, target).isEmpty();
    }

    /** When a footstep of the player is about to make a sound or a game event. */
    public void noteFootstep() {
        this.disturbed = true;
    }

    /**
     * In place of vanilla's {@code findSupportingBlock} for a player on the ground, which it does twice after a move:
     * what the turn has found in this very area, or null if vanilla has to look.
     */
    public @Nullable Footing footing(ServerPlayer player, AABB area) {
        SolvedMove answer = this.usedAnswer;
        Footing footing = answer == null ? null : answer.footing();
        if (footing == null || !footing.area().equals(area) || !this.isAtEnd(player, answer)) {
            return null;
        }
        this.supported.increment();
        return footing;
    }

    /** Whether vanilla needn't look for fluids around the player, because a turn has found none where they are. */
    public boolean isDry(ServerPlayer player) {
        SolvedMove answer = this.usedAnswer;
        if (answer == null || !answer.dry() || player.isPassenger() || !this.isAtEnd(player, answer)) {
            return false;
        }
        this.dry.increment();
        return true;
    }

    /** Whether the player is exactly where the answer's move ends, with the terrain that is there now. */
    private boolean isAtEnd(ServerPlayer player, SolvedMove answer) {
        return player.position().equals(answer.to()) && player.getBoundingBox().equals(answer.end())
                && this.isCurrent(player, answer);
    }

    /** After vanilla has handled a move, or failed to. */
    public void end(ServerPlayer player) {
        PlayerMove move = this.handling;
        if (move != null) {
            this.finish(player, move);
        }
        this.handling = null;
        this.usedAnswer = null;
        this.follow(player);
    }

    private void finish(ServerPlayer player, PlayerMove move) {
        // Lets go of the terrain.
        move.setAnswer(null);
        this.handled = move.sequence();
        this.moves.finish(this.handled);
        if (move.position() == null || this.base == null) {
            return;
        }

        this.expectedBox = this.base.dimensions().makeBoundingBox(move.position());
        if (!player.getBoundingBox().equals(this.expectedBox)) {
            this.corrected.increment();
        } else if (this.usedAnswer != null) {
            this.applied.increment();
        }
    }

    /** Whether the answer is about this player in this level, with the terrain that is there now. */
    private boolean isCurrent(ServerPlayer player, SolvedMove answer) {
        if (player != this.player || answer.life() != this.life || this.hostTerrain == null
                || this.simulation == null || WorldSimulation.of(player.level()) != this.simulation) {
            return false;
        }

        try {
            return answer.isCurrent(this.hostTerrain);
        } finally {
            this.hostPlan.clear();
        }
    }

    /** Tells the turns where the player is, if that isn't where they have them. */
    private void follow(ServerPlayer player) {
        if (this.closed) {
            return;
        }
        WorldSimulation simulation = isOrdinary(player) ? WorldSimulation.of(player.level()) : null;
        if (simulation == null) {
            this.pause();
            return;
        }
        AABB box = player.getBoundingBox();
        boolean sameLife = player == this.player && simulation == this.simulation;
        float stepHeight = player.maxUpStep();
        if (sameLife && this.base != null && box.equals(this.expectedBox)
                && this.base.stepHeight() == stepHeight) {
            return;
        }

        EntityDimensions dimensions = player.getDimensions(player.getPose());
        Vec3 position = player.position();
        if (!PlayerMove.canReach(position) || !dimensions.makeBoundingBox(position).equals(box)) {
            this.pause();
            return;
        }

        TurnHandle handle = Objects.requireNonNull(this.handle);
        if (!sameLife) {
            this.life++;
            this.player = player;
            this.simulation = simulation;
            this.hostTerrain = simulation.columns().view(this.hostPlan);
            this.turnTerrain = simulation.columns().view(this.turnPlan, handle);
        }
        this.expectedBox = box;
        this.base = new MoveBase(this.life, this.handled, position, dimensions, stepHeight,
                Objects.requireNonNull(this.turnTerrain));
        this.moves.setBase(this.base);
        handle.signal();
    }

    /** Whether the player walks by themselves. Everybody else is left to vanilla. */
    private static boolean isOrdinary(ServerPlayer player) {
        return player.getClass() == ServerPlayer.class && player.isAlive() && !player.isRemoved()
                && !player.isChangingDimension() && !player.isPassenger() && !player.isSleeping()
                && !player.isSpectator() && !player.noPhysics && !player.getAbilities().flying
                && !player.isFallFlying() && !player.isAutoSpinAttack() && !player.isSwimming();
    }

    private void pause() {
        if (this.base != null) {
            // A move answered before a ride or a change of game mode must not survive it.
            this.life++;
            this.base = null;
            this.moves.setBase(null);
        }
    }

    /** When the player leaves, before they are removed. Moves that are still queued are vanilla's. */
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.pause();
        Objects.requireNonNull(this.handle).retire();
        this.player = null;
        this.simulation = null;
        this.hostTerrain = null;
        this.turnTerrain = null;
    }

    /** Any thread. */
    public MovementProgress progress() {
        return new MovementProgress(this.moves.received(), this.moves.refused(), this.moves.solved(),
                this.moves.left(), this.applied.sum(), this.unanswered.sum(), this.stale.sum(),
                this.obstructed.sum(), this.corrected.sum(), this.supported.sum(), this.dry.sum(),
                this.undisturbed.sum());
    }
}
