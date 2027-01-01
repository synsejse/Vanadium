package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.action.BreakRequest.Verdict;
import com.synsenetwork.vanadium.session.PacketGroup;
import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.session.PredictedAction;
import com.synsenetwork.vanadium.session.PredictionReceipts;
import com.synsenetwork.vanadium.session.PredictionReceipts.Reception;
import com.synsenetwork.vanadium.session.SessionRoute;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * The block actions of one connection that the client has predicted, and their acknowledgements. An instant break can
 * wait for a {@link BreakTurn} that checks it. Vanilla does everything else when it arrives, and the break too in the
 * end, once: live blocks, drops, statistics and advancements are only ever touched here. Server thread.
 *
 * <p>The player's actions happen in the order they came. What depends on an open break settles it first, without its
 * verdict ({@link #settleAll}), so the server thread never waits for a worker.
 *
 * <p>Vanilla sends the changes and corrections itself, past our {@link PacketOutput} and without regard to a client
 * that reads slowly. So none of them goes into the output, where it could get old and bring back a block that is gone.
 * Only the acknowledgement does, on the event loop behind all that vanilla sent before. If it is late, the client
 * merely keeps its prediction for longer, and if the client is in another level by then, it is dropped.
 */
public final class PredictedActions implements AutoCloseable {
    /** Breaks that are open at a time. Another one settles them. */
    static final int MAX_OPEN = BreakTurn.MAX_QUEUED;

    /** Actions that wait for a client to read. Later ones share one acknowledgement, {@link #unreceived}. */
    static final int MAX_UNSETTLED = 64;

    /** After so many ticks a break goes on without its verdict. Terrain that isn't captured yet takes one or two. */
    static final int MAX_OPEN_TICKS = 2;

    /** The receipts only ever see this session, so nothing has to tell it apart. */
    private static final long SESSION_LIFE = 0;

    /** {@link PredictionReceipts#resetRoute} wants a packet. The client's predictions begin at 1, so it ends none. */
    private static final PacketGroup RESET = PacketGroup.ofSmall(new ClientboundBlockChangedAckPacket(0));

    private final PredictionReceipts receipts;
    private final Executor eventLoop;
    private final ActionHost host;
    private final BreakTurn turn;

    /** Oldest first. All actions before them are done, and none after them. */
    private final ArrayDeque<BreakRequest> open = new ArrayDeque<>();

    /** Done since the last {@link #endTick}, and received. */
    private final List<PredictedAction> finished = new ArrayList<>();

    /** The highest number that vanilla is done with and that the receipts haven't received, or 0. */
    private int unreceived;

    /** The input that vanilla handles for the second time, or null. */
    private @Nullable ServerboundPlayerActionPacket replayed;

    /** The level that the client has been told of last. */
    private ResourceKey<Level> dimension;
    private SessionRoute route = new SessionRoute(SESSION_LIFE, 1, 1);

    /** The receipts have still to change to {@link #route}: the client hasn't read the change before. */
    private boolean resetOwed;

    /** The client may not know yet that it has another level: what it sends is about the one before. */
    private boolean fenced;

    /** The id of the last teleport before {@link #dimension}. Its confirmation still comes from the level before. */
    private int lastTeleportBefore;

    private long ticks;

    /** @param eventLoop the connection's, on which vanilla's packets are written in the order they were sent */
    PredictedActions(PacketOutput output, Executor eventLoop, ResourceKey<Level> dimension, ActionHost host,
                     BreakTurn turn) {
        this.eventLoop = eventLoop;
        this.dimension = dimension;
        this.host = host;
        this.turn = turn;
        // Nobody has to be told of room: endTick asks anew.
        this.receipts = new PredictionReceipts(output, this.route, MAX_UNSETTLED, () -> { });
    }

    /** For a listener whose player is about to join. Null if no Vanadium runs. */
    public static @Nullable PredictedActions of(ServerGamePacketListenerImpl listener, PacketOutput output,
                                                Executor eventLoop) {
        VanadiumServer server = VanadiumServer.instance();
        if (server == null) {
            return null;
        }

        int home = Math.floorMod(listener.player.getUUID().hashCode(), server.turns().workerCount());
        return new PredictedActions(output, eventLoop, listener.player.level().dimension(),
                new LiveActions(listener), new BreakTurn(server.publications(), server.turns(), home));
    }

    /**
     * Takes an input in front of vanilla's handler, which must not run if this returns true.
     *
     * @param teleporting whether the client still has to confirm a teleport
     */
    public boolean receive(ServerboundPlayerActionPacket packet, boolean teleporting) {
        if (packet == this.replayed) {
            return false;
        }
        this.liftFence(teleporting);
        if (this.isFromOldLevel(packet.getSequence())) {
            return true;
        }

        BreakInput input = this.host.capture(packet);
        if (input != null && this.open(packet, input)) {
            return true;
        }

        // Also for what isn't predicted: dropping or swapping items changes the hand that an open break used.
        this.settleAll();
        if (this.isFromOldLevel(packet.getSequence())) {
            return true;
        }
        return switch (packet.getAction()) {
            case START_DESTROY_BLOCK, STOP_DESTROY_BLOCK ->
                    this.refuseUnloaded(packet.getSequence(), packet.getPos());
            default -> false;
        };
    }

    /** {@link #receive(ServerboundPlayerActionPacket, boolean)} for an item that is used on a block. */
    public boolean receive(ServerboundUseItemOnPacket packet, boolean teleporting) {
        this.liftFence(teleporting);
        if (this.isFromOldLevel(packet.sequence())) {
            return true;
        }

        this.settleAll();
        if (this.isFromOldLevel(packet.sequence())) {
            return true;
        }
        // Vanilla also reads the block beside the one that was hit.
        BlockPos pos = packet.hitResult().getBlockPos();
        BlockPos beside = pos.relative(packet.hitResult().getDirection());
        if (this.refuseUnloaded(packet.sequence(), pos) || this.refuseUnloaded(packet.sequence(), beside)) {
            // The client has already taken the item from its hand.
            this.host.correctInventory();
            return true;
        }
        return false;
    }

    /** {@link #receive(ServerboundPlayerActionPacket, boolean)} for an item that is used on no block. */
    public boolean receive(ServerboundUseItemPacket packet, boolean teleporting) {
        this.liftFence(teleporting);
        if (this.isFromOldLevel(packet.sequence())) {
            return true;
        }

        this.settleAll();
        return this.isFromOldLevel(packet.sequence());
    }

    /**
     * Whether the client did it in a level that it has left since, and has forgotten the prediction. Such an input is
     * dropped. To be asked again after {@link #settleAll}: a break can send the player to another level.
     */
    private boolean isFromOldLevel(int sequence) {
        return this.fenced && sequence > 0;
    }

    /** A teleport follows each change of the level, and its confirmation is the client's first word from there. */
    private void liftFence(boolean teleporting) {
        this.fenced &= teleporting;
    }

    /**
     * The client has confirmed a teleport. Vanilla only takes the latest, and sends another one every second until
     * then, but the first one from the new level already shows that the client is there.
     */
    public void confirmTeleport(int id) {
        this.fenced &= id <= this.lastTeleportBefore;
    }

    /** Vanilla would load the chunk and wait for it. Acknowledging the action alone takes the prediction back. */
    private boolean refuseUnloaded(int sequence, BlockPos pos) {
        if (this.host.isLoaded(pos)) {
            return false;
        }
        this.noteHandled(sequence);
        return true;
    }

    /** False if vanilla has to handle the input now: the client didn't predict it, or has too much to read already. */
    private boolean open(ServerboundPlayerActionPacket packet, BreakInput input) {
        if (packet.getSequence() == 0 || this.resetOwed) {
            return false;
        }
        if (this.open.size() == MAX_OPEN) {
            this.settleAll();
            if (this.isFromOldLevel(packet.getSequence())) {
                return true;
            }
        }
        PredictedAction receipt =
                new PredictedAction(this.route, packet.getSequence(), List.of(packet.getPos()));
        if (this.receipts.receive(receipt) != Reception.RECEIVED) {
            return false;
        }

        BreakRequest request = new BreakRequest(input, packet, receipt, this.ticks);
        this.open.add(request);
        if (!this.turn.submit(request)) {
            this.settleAll();
        }
        return true;
    }

    /** Settles the breaks that are checked, up to the first that isn't. Before the level sends its changed blocks. */
    public void settleChecked() {
        BreakRequest request;
        while ((request = this.open.peek()) != null && request.verdict() != null) {
            this.open.remove();
            this.settle(request);
        }
    }

    /**
     * Settles all open breaks now, checked or not. Before anything of this player that depends on them, such as their
     * next action or another item in the hand.
     */
    public void settleAll() {
        BreakRequest request;
        // One at a time: a break can have consequences that end the others, such as a command that moves the player.
        while ((request = this.open.poll()) != null) {
            this.settle(request);
        }
    }

    private void settle(BreakRequest request) {
        request.markSettled();
        if (request.verdict() == Verdict.REFUSED || !this.host.isUnchanged(request.input)) {
            // Somebody else was faster. Vanilla would begin to dig at what is there now.
            this.host.correctBlock(request.input.pos());
        } else {
            this.replayed = request.packet;
            try {
                this.host.replay(request.packet);
            } finally {
                this.replayed = null;
            }
        }
        // The break may have sent the player to another level, where the client counts anew.
        if (request.receipt.route().equals(this.route)) {
            this.finished.add(request.receipt);
        }
    }

    /** In place of vanilla's acknowledgement: it is done, or about to be, with all actions up to this number. */
    public void noteHandled(int sequence) {
        // A replayed one has its receipt, and a number from the old level would hide those from the new one.
        if (this.replayed == null && !this.fenced) {
            this.unreceived = Math.max(this.unreceived, sequence);
        }
    }

    /**
     * Acknowledges what is done. Once per tick, after the levels have sent their changed blocks and inventories.
     *
     * @param teleporting whether the client still has to confirm a teleport
     */
    public void endTick(boolean teleporting) {
        this.ticks++;
        this.liftFence(teleporting);
        if (this.resetOwed) {
            this.resetRoute();
        }
        if (this.unreceived > 0 && !this.resetOwed) {
            PredictedAction handled = new PredictedAction(this.route, this.unreceived, List.of());
            if (this.receipts.receive(handled) == Reception.RECEIVED) {
                this.unreceived = 0;
                this.finished.add(handled);
            }
        }
        this.acknowledgeFinished();

        // Last, as the changes are only sent in the next tick.
        BreakRequest oldest = this.open.peek();
        if (oldest != null && this.ticks - oldest.openedTick >= MAX_OPEN_TICKS) {
            this.settleAll();
        }
    }

    /**
     * From the event loop, behind what vanilla sent until now. Appended from here, an acknowledgement could be written
     * by a turn of the output that is queued already, and the client would see its block come back for a moment.
     */
    private void acknowledgeFinished() {
        if (this.finished.isEmpty()) {
            return;
        }

        List<PredictedAction> actions = List.copyOf(this.finished);
        this.finished.clear();
        this.runOnEventLoop(() -> {
            for (PredictedAction action : actions) {
                this.receipts.complete(action, PacketGroup.EMPTY);
            }
        });
    }

    private void runOnEventLoop(Runnable task) {
        try {
            this.eventLoop.execute(task);
        } catch (RejectedExecutionException _) {
            // The event loop is shut down, and nobody is left to tell.
        }
    }

    /**
     * Directly before the client hears of a respawn or another level. Open breaks are given up: they belong to the
     * player who is gone.
     *
     * @param next the level that the client gets
     * @param lastTeleport the id of the last teleport that the client was sent
     */
    public void respawn(ResourceKey<Level> next, int lastTeleport) {
        if (next.equals(this.dimension)) {
            // The client keeps its level, its predictions and its count, so all of them still need their answer.
            for (BreakRequest request : this.open) {
                request.markSettled();
                this.host.correctBlock(request.input.pos());
                this.finished.add(request.receipt);
            }
            this.open.clear();
            return;
        }

        this.abandonOpen();
        this.finished.clear();
        this.unreceived = 0;
        this.dimension = next;
        this.fenced = true;
        this.lastTeleportBefore = lastTeleport;
        SessionRoute nextRoute =
                new SessionRoute(SESSION_LIFE, this.route.playerLife() + 1, this.route.viewLife() + 1);
        this.route = nextRoute;
        // Vanilla's packet is the next task there. What the client hasn't read by then is for its old level.
        this.runOnEventLoop(() -> this.receipts.forgetBefore(nextRoute));
        this.resetRoute();
    }

    private void resetRoute() {
        this.resetOwed = !this.receipts.resetRoute(this.route, RESET);
    }

    private void abandonOpen() {
        this.open.forEach(BreakRequest::markSettled);
        this.open.clear();
    }

    /** When the player leaves the world. Open breaks don't happen. Calling it again does nothing. */
    @Override
    public void close() {
        this.abandonOpen();
        this.turn.retire();
    }
}
