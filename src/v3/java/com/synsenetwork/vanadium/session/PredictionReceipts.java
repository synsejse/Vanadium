package com.synsenetwork.vanadium.session;

import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The block actions one session still has to acknowledge, in the order they came. The client ends all its predictions
 * up to the acknowledged number, so an action waits for those before it. Its changes or corrections and the
 * acknowledgement enter the {@link PacketOutput} as one group. Other sessions are never part of that order.
 *
 * <p>The session's input receives actions and changes the route, one call at a time. Results come from any thread. None
 * of them waits: a thread that finds another one settling leaves the rest to it.
 */
public final class PredictionReceipts {
    /** What became of an action that came in. */
    public enum Reception {
        RECEIVED,
        /** Too many are unsettled. The input holds the action back until it hears of room. */
        FULL,
        /** It is from before a change of the route, and nobody waits for its result. */
        STALE,
        CLOSED
    }

    /** What became of a result. */
    public enum Completion {
        ACCEPTED,
        /** The action has a result, and keeps it. */
        DUPLICATE,
        /** The route changed or the session ended first. Nothing of the result is sent. */
        STALE
    }

    /**
     * Ends the route of all actions before it.
     *
     * @param next the route that follows
     * @param packets what follows the results they have
     * @param resets whether that makes the client forget its predictions, and count from the start
     */
    private record RouteChange(SessionRoute next, PacketGroup packets, boolean resets) {
    }

    private final PacketOutput output;
    private final int capacity;
    private final PacketOutput.SpaceListener onRoom;

    /** {@link PredictedAction}s and the {@link RouteChange}, in the order they came. */
    private final Queue<Object> received = new ConcurrentLinkedQueue<>();

    /** Actions in {@link #received}. Only the input adds to it. */
    private final AtomicInteger unsettled = new AtomicInteger();

    /** Set once the change is in {@link #received}, so that whoever sees it finds it there. */
    private volatile @Nullable RouteChange change;

    private volatile SessionRoute route;

    /** An action or a route change was turned away since the input last heard of room for one. */
    private volatile boolean actionRefused;
    private volatile boolean changeRefused;

    /** Calls of {@link #settle} that are not worked off. Whoever raises it from 0 settles for all of them. */
    private final AtomicInteger calls = new AtomicInteger();

    /**
     * Only the settling thread uses these: the number last acknowledged, and the highest before a route change. The
     * client's predictions begin at 1, so 0 stands for none.
     */
    private int acknowledged;
    private int highestBeforeChange;

    /** The oldest {@link SessionRoute#viewLife} whose predictions the client still has. Only the event loop uses it. */
    private long oldestView;

    /**
     * @param capacity how many actions can be unsettled
     * @param onRoom runs after an action or route change was turned away, once it can come again or the output is
     *     closed; on any thread, so it only wakes the input
     */
    public PredictionReceipts(PacketOutput output, SessionRoute route, int capacity, PacketOutput.SpaceListener onRoom) {
        if (capacity < 1) {
            throw new IllegalArgumentException("No room for an action: " + capacity);
        }
        this.output = output;
        this.route = route;
        this.oldestView = route.viewLife();
        this.capacity = capacity;
        this.onRoom = onRoom;
        output.onSpace(this::settle);
    }

    /** Any thread. */
    public SessionRoute route() {
        return this.route;
    }

    /** Gives an action its place, before anybody works on it. The session's input. */
    public Reception receive(PredictedAction action) {
        if (this.output.isClosed()) {
            return Reception.CLOSED;
        }
        if (!action.route().equals(this.route)) {
            return Reception.STALE;
        }
        if (this.unsettled.get() >= this.capacity) {
            // Noted before the second look: whoever makes room or closes the output after it sees the note.
            this.actionRefused = true;
            if (this.output.isClosed()) {
                return Reception.CLOSED;
            }
            if (this.unsettled.get() >= this.capacity) {
                return Reception.FULL;
            }
        }

        action.markReceived();
        this.unsettled.incrementAndGet();
        this.received.add(action);
        return Reception.RECEIVED;
    }

    /**
     * Takes the result of a received action. Any thread.
     *
     * @param effects the changes it made, or the blocks as they are if it was turned down; can be empty
     */
    public Completion complete(PredictedAction action, PacketGroup effects) {
        this.output.checkAppendable(this.acknowledge(effects, action.route(), action.sequence()));
        if (this.output.isClosed() || !action.route().equals(this.route)) {
            return Completion.STALE;
        }
        if (!action.complete(effects)) {
            return action.isCancelled() ? Completion.STALE : Completion.DUPLICATE;
        }

        this.settle();
        return Completion.ACCEPTED;
    }

    /** The actions that {@link #changeRoute}'s corrections have to cover, oldest first. The session's input. */
    public List<PredictedAction> unsettled() {
        List<PredictedAction> actions = new ArrayList<>();
        for (Object next : this.received) {
            if (next instanceof PredictedAction action) {
                actions.add(action);
            }
        }
        return actions;
    }

    /**
     * Changes the route where the client keeps its level, such as for a teleport. Results that are there are sent,
     * the other actions are cancelled, and {@code corrections} and one acknowledgement end their predictions. The
     * session's input.
     *
     * @param corrections the blocks of {@link #unsettled()} as they are once nothing of the old route can change them
     * @return false if the last change still waits for the client; nothing has happened then
     */
    public boolean changeRoute(SessionRoute next, PacketGroup corrections) {
        this.output.checkAppendable(this.acknowledge(corrections, next, 0));
        return this.change(next, new RouteChange(next, corrections, false));
    }

    /**
     * Changes the route with packets that give the client a new level, such as a respawn. Results that are there are
     * sent before them. Nothing of the old route is acknowledged after them, as the client counts from the start. The
     * session's input.
     *
     * <p>If the packet with the new level doesn't go through the output, {@link #forgetBefore} has to go with it.
     *
     * @return false if the last change still waits for the client; nothing has happened then
     */
    public boolean resetRoute(SessionRoute next, PacketGroup reset) {
        if (reset.isEmpty()) {
            throw new IllegalArgumentException("Nothing makes the client forget its predictions");
        }
        this.output.checkAppendable(reset);
        return this.change(next, new RouteChange(next, reset, true));
    }

    /**
     * Drops the acknowledgements from before {@code next} that still wait in the output, as the client is about to
     * forget those predictions. Effects are not dropped. The event loop, directly before it writes the packet with the
     * new level, and also if {@link #resetRoute} has to wait.
     */
    public void forgetBefore(SessionRoute next) {
        this.oldestView = next.viewLife();
    }

    /** The event loop. */
    boolean isForgotten(long view) {
        return view < this.oldestView;
    }

    private boolean change(SessionRoute next, RouteChange change) {
        if (next.equals(this.route)) {
            throw new IllegalArgumentException("The session already has " + next);
        }
        if (this.change != null) {
            this.changeRefused = true;
            if (this.change != null) {
                return false;
            }
        }

        this.route = next;
        this.received.add(change);
        this.change = change;
        this.settle();
        return true;
    }

    /** Sends what is ready, or leaves that to the thread that is at it. */
    private void settle() {
        if (this.calls.getAndIncrement() != 0) {
            return;
        }

        int seen = 1;
        do {
            this.sendSettled();
            this.noteRoom();
            seen = this.calls.addAndGet(-seen);
        } while (seen != 0);
    }

    /** A route change needs no room among the actions: it may be what settles them. */
    private void noteRoom() {
        boolean actionFits = this.actionRefused
                && (this.output.isClosed() || this.unsettled.get() < this.capacity);
        boolean changeFits = this.changeRefused && this.change == null;
        if (!actionFits && !changeFits) {
            return;
        }

        if (actionFits) {
            this.actionRefused = false;
        }
        if (changeFits) {
            this.changeRefused = false;
        }
        this.onRoom.wake();
    }

    /** Ends at an action without a result, or when the output is full: {@link PacketOutput#onSpace} resumes it. */
    private void sendSettled() {
        while (!this.output.isClosed()) {
            RouteChange change = this.change;
            Object next = this.received.peek();
            if (next == null) {
                return;
            }

            if (next instanceof PredictedAction action) {
                boolean settled = change == null ? this.sendAcknowledged(action) : this.sendBeforeChange(action);
                if (!settled) {
                    return;
                }
                this.received.remove();
                this.unsettled.decrementAndGet();
                continue;
            }

            // Not announced yet: the input settles once it is.
            if (change == null || !this.sendChange(change)) {
                return;
            }
            this.received.remove();
            this.change = null;
        }

        this.received.clear();
        this.change = null;
    }

    private boolean sendAcknowledged(PredictedAction action) {
        PacketGroup effects = action.effects();
        if (effects == null) {
            return false;
        }

        // A number that isn't higher, such as 0 for an unpredicted action, has nothing left to end.
        boolean acknowledges = action.sequence() > this.acknowledged;
        if (!this.send(acknowledges ? this.acknowledge(effects, action.route(), action.sequence()) : effects)) {
            return false;
        }
        if (acknowledges) {
            this.acknowledged = action.sequence();
        }
        return true;
    }

    /** Sends a result without acknowledging it, as actions before it may have been cancelled. */
    private boolean sendBeforeChange(PredictedAction action) {
        if (!action.cancel() && !action.isCancelled() && !this.send(action.effects())) {
            return false;
        }
        this.highestBeforeChange = Math.max(this.highestBeforeChange, action.sequence());
        return true;
    }

    private boolean sendChange(RouteChange change) {
        boolean acknowledges = !change.resets && this.highestBeforeChange > this.acknowledged;
        if (!this.send(acknowledges
                ? this.acknowledge(change.packets, change.next, this.highestBeforeChange) : change.packets)) {
            return false;
        }

        if (change.resets) {
            this.acknowledged = 0;
        } else if (acknowledges) {
            this.acknowledged = this.highestBeforeChange;
        }
        this.highestBeforeChange = 0;
        return true;
    }

    private boolean send(PacketGroup group) {
        return group.isEmpty() || this.output.tryAppend(group) == PacketOutput.Admission.ACCEPTED;
    }

    private PacketGroup acknowledge(PacketGroup effects, SessionRoute route, int sequence) {
        return effects.withSmall(new Acknowledgement(this, route.viewLife(),
                new ClientboundBlockChangedAckPacket(sequence)));
    }
}
