package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.action.BreakRequest.Verdict;
import com.synsenetwork.vanadium.player.ReadyMoves;
import com.synsenetwork.vanadium.session.PacketGroup;
import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.session.PredictedAction;
import com.synsenetwork.vanadium.session.PredictionReceipts;
import com.synsenetwork.vanadium.session.PredictionReceipts.Reception;
import com.synsenetwork.vanadium.session.SessionRoute;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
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

/**
 * The block actions of one connection that the client has predicted, and their acknowledgements. An instant break can
 * wait for a {@link BreakTurn} that checks it. Vanilla does everything else when it arrives, and the break too in the
 * end, once: live blocks, drops, statistics and advancements are only ever touched here. Server thread, except for
 * {@link #arrive}.
 *
 * <p>The player's actions happen in the order they came. What depends on an open break settles it first, without its
 * verdict ({@link #settleAll}), so the server thread never waits for a worker.
 *
 * <p>A break doesn't wait for a tick. Its arrival and its verdict each wake the server thread, which goes on with this
 * connection alone ({@link #advance}): with its packets up to the break, in their order, and then with the changed
 * blocks and the acknowledgement. What can't be done then is left to the tick. The player's moves take the same way
 * once a turn has worked them out, and so keep their place among the actions.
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

    /** After so many ticks a break goes on without its verdict, which only a worker that is held up still owes. */
    static final int MAX_OPEN_TICKS = 2;

    /** Packets in one {@link #advance}, after which the server thread gets on with its tick. Chosen, not measured. */
    static final int MAX_ADVANCED = 32;

    /** The receipts only ever see this session, so nothing has to tell it apart. */
    private static final long SESSION_LIFE = 0;

    /** {@link PredictionReceipts#resetRoute} wants a packet. The client's predictions begin at 1, so it ends none. */
    private static final PacketGroup RESET = PacketGroup.ofSmall(new ClientboundBlockChangedAckPacket(0));

    private final PredictionReceipts receipts;
    private final PacketOutput output;
    private final ActionHost host;
    private final BreakTurn turn;
    private final ReadySession session;
    private final ArrivedPackets arrived = new ArrivedPackets();

    /** Oldest first. All actions before them are done, and none after them. */
    private final ArrayDeque<BreakRequest> open = new ArrayDeque<>();

    /** Done since the last {@link #endTick}, and received. */
    private final List<PredictedAction> finished = new ArrayList<>();

    /** The highest number that vanilla is done with and that the receipts haven't received, or 0. */
    private int unreceived;

    /** Of breaks that are done while the clients may not have been sent their changes. In {@link #dimension}. */
    private final List<BlockPos> changed = new ArrayList<>();

    /**
     * An item was used since the last {@link #endTick}. It can have changed blocks anywhere near, which only the
     * level's tick is sure to send, so nothing is acknowledged before.
     */
    private boolean itemUsed;

    private boolean advancing;
    private boolean closed;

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

    PredictedActions(PacketOutput output, ResourceKey<Level> dimension, ActionHost host,
                     BreakTurn turn, ReadyActions ready) {
        this.output = output;
        this.dimension = dimension;
        this.host = host;
        this.turn = turn;
        this.session = new ReadySession(ready, this);
        // Nobody has to be told of room: endTick asks anew.
        this.receipts = new PredictionReceipts(output, this.route, MAX_UNSETTLED, () -> { });
    }

    /** For a listener whose player is about to join. Null if no Vanadium runs. */
    public static @Nullable PredictedActions of(ServerGamePacketListenerImpl listener, PacketOutput output) {
        VanadiumServer server = VanadiumServer.instance();
        if (server == null) {
            return null;
        }

        int home = Math.floorMod(listener.player.getUUID().hashCode(), server.turns().workerCount());
        return new PredictedActions(output, listener.player.level().dimension(),
                new LiveActions(listener), new BreakTurn(server.publications(), server.turns(), home),
                ((ReadyActionsAccess) server.server()).vanadium$readyActions());
    }

    /** Where the turns of this connection's moves announce them. Any thread. */
    public ReadyMoves readyMoves() {
        return this.session;
    }

    /** Notes a packet that vanilla is about to queue for the next tick. Event loop. */
    public void arrive(Packet<?> packet) {
        this.arrived.add(packet);
        if (ArrivedPackets.isBreak(packet)) {
            this.session.announce();
        }
    }

    /** When vanilla's queue gets to a packet. False if it must not be handled, because it was already. */
    public boolean begin(Packet<?> packet) {
        return this.arrived.begin(packet);
    }

    /** Goes as far as it can with the breaks and moves before the next tick, when {@link ReadyActions} gets to them. */
    void advance() {
        if (this.closed) {
            return;
        }

        this.advancing = true;
        try {
            this.settleChecked();
            this.handleArrived();
        } finally {
            this.advancing = false;
        }
        this.acknowledgeNow();
    }

    /**
     * Ends behind the last break and the last move that is worked out, as nobody waits for the rest, or at what has to
     * wait for its tick.
     */
    private void handleArrived() {
        for (int i = 0; i < MAX_ADVANCED; i++) {
            Packet<?> next = this.arrived.next();
            if (this.closed || next == null || !this.arrived.hasBreak() && !this.host.hasReadyMove()
                    || !this.host.canHandleNow(next)) {
                return;
            }
            if (next instanceof ServerboundMovePlayerPacket && !this.open.isEmpty()) {
                // The break belongs to where the player was. Its verdict brings the server thread back.
                return;
            }
            this.arrived.takeNext();
            this.host.handle(next);
        }
        this.session.announce();
    }

    /** Sends the changes of the breaks that are done, and acknowledges these behind them. */
    private void acknowledgeNow() {
        this.changed.forEach(this.host::sendChanges);
        this.changed.clear();
        if (this.itemUsed || this.resetOwed) {
            return;
        }
        this.receiveHandled();
        this.acknowledgeFinished();
    }

    /** For what is done outside of {@link #advance}, such as by vanilla's queue at the start of a tick. */
    private void acknowledgeSoon() {
        if (!this.advancing && !this.itemUsed) {
            this.session.announce();
        }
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
            case START_DESTROY_BLOCK, STOP_DESTROY_BLOCK -> {
                if (this.refuseUnloaded(packet.getSequence(), packet.getPos())) {
                    yield true;
                }
                this.changed.add(packet.getPos());
                yield false;
            }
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
        this.itemUsed = true;
        return false;
    }

    /** {@link #receive(ServerboundPlayerActionPacket, boolean)} for an item that is used on no block. */
    public boolean receive(ServerboundUseItemPacket packet, boolean teleporting) {
        this.liftFence(teleporting);
        if (this.isFromOldLevel(packet.sequence())) {
            return true;
        }

        this.settleAll();
        if (this.isFromOldLevel(packet.sequence())) {
            return true;
        }
        this.itemUsed = true;
        return false;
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

        BreakRequest request = new BreakRequest(input, packet, receipt, this.ticks, this.session);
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
                this.host.handle(request.packet);
            } finally {
                this.replayed = null;
            }
        }
        // The break may have sent the player to another level, where the client counts anew.
        if (request.receipt.route().equals(this.route)) {
            this.changed.add(request.input.pos());
            this.finished.add(request.receipt);
            this.acknowledgeSoon();
        }
    }

    /** In place of vanilla's acknowledgement: it is done, or about to be, with all actions up to this number. */
    public void noteHandled(int sequence) {
        // A replayed one has its receipt, and a number from the old level would hide those from the new one.
        if (this.replayed == null && !this.fenced) {
            this.unreceived = Math.max(this.unreceived, sequence);
            this.acknowledgeSoon();
        }
    }

    /**
     * Acknowledges what {@link #advance} has not. Once per tick, after the levels have sent their changed blocks and
     * inventories.
     *
     * @param teleporting whether the client still has to confirm a teleport
     */
    public void endTick(boolean teleporting) {
        this.ticks++;
        this.liftFence(teleporting);
        if (this.resetOwed) {
            this.resetRoute();
        }
        if (!this.resetOwed) {
            this.receiveHandled();
        }
        this.acknowledgeFinished();
        this.changed.clear();
        this.itemUsed = false;

        // Last, as the changes are only sent in the next tick.
        BreakRequest oldest = this.open.peek();
        if (oldest != null && this.ticks - oldest.openedTick >= MAX_OPEN_TICKS) {
            this.settleAll();
        }
    }

    /** Nothing if the client still has too much to read. Then the next tick tries again. */
    private void receiveHandled() {
        if (this.unreceived == 0) {
            return;
        }
        PredictedAction handled = new PredictedAction(this.route, this.unreceived, List.of());
        if (this.receipts.receive(handled) == Reception.RECEIVED) {
            this.unreceived = 0;
            this.finished.add(handled);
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
        this.output.afterPackets(() -> {
            for (PredictedAction action : actions) {
                this.receipts.complete(action, PacketGroup.EMPTY);
            }
        });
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
        this.changed.clear();
        this.unreceived = 0;
        this.dimension = next;
        this.fenced = true;
        this.lastTeleportBefore = lastTeleport;
        SessionRoute nextRoute =
                new SessionRoute(SESSION_LIFE, this.route.playerLife() + 1, this.route.viewLife() + 1);
        this.route = nextRoute;
        // Vanilla's packet is the next task there. What the client hasn't read by then is for its old level.
        this.output.afterPackets(() -> this.receipts.forgetBefore(nextRoute));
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
        this.closed = true;
        this.abandonOpen();
        this.turn.retire();
    }
}
