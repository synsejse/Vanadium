package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * The moves of one session, in the order in which they arrived. A turn works each one out from where the one before it
 * ends, without waiting for the server thread to get there. Once the next moves have their answers it announces them,
 * and the server thread makes them without waiting for a tick. {@link PlayerMovement} gives it the moves and has the
 * last word: an answer only counts if the player turns out to be where the turn assumed.
 *
 * <p>Whoever gives it something has to signal its handle. Knows nothing of a live world, so that tests need none.
 */
final class PlayerMoves implements Turn {
    /** Moves that arrived and weren't let go of by a turn. A client sends one per tick, so this is about 3 s. */
    static final int CAPACITY = 64;

    /** Then others have their turns first. Chosen, not measured. */
    private static final int MOVES_PER_TURN = 16;

    private final UUID player;
    private final MoveSolver solver;
    private final ReadyMoves readyMoves;

    /** What the terrain of the bases is read with. Only for that: the server thread checks the sections themselves. */
    private final Plan plan;

    /** From the event loop to the turn. */
    private final Queue<PlayerMove> inbox = new ConcurrentLinkedQueue<>();

    /** Moves in {@link #inbox} and {@link #pending}, never more than {@link #CAPACITY}. */
    private final AtomicInteger open = new AtomicInteger();

    /** Both are written by the server thread. The base is null while vanilla has to do everything. */
    private volatile @Nullable MoveBase base;
    private volatile long handled;

    /** Written by the turn: it owes nothing to any move up to this one. The server thread needn't have handled them. */
    private volatile long ready;

    private volatile MoveGate gate = MoveGate.OPEN;

    private final LongAdder received = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private final LongAdder solved = new LongAdder();
    private final LongAdder left = new LongAdder();

    /** The rest is the turn's. Oldest first. */
    private final ArrayDeque<PlayerMove> pending = new ArrayDeque<>();

    /** The base that {@link #start} comes from. */
    private @Nullable MoveBase current;

    /** Where the player is before the first pending move, or null if a move in between is missing. */
    private @Nullable Vec3 start;

    /** The last move that {@link #start} includes. */
    private long startSequence;

    /**
     * @param plan           the one that the terrain of all bases is read with. The turns clear it
     * @param changingShapes as for {@link MoveSolver}
     * @param readyMoves     is told when the server thread can go on
     */
    PlayerMoves(UUID player, Plan plan, BitSet changingShapes, ReadyMoves readyMoves) {
        this.player = player;
        this.plan = plan;
        this.solver = new MoveSolver(changingShapes);
        this.readyMoves = readyMoves;
    }

    /** One thread, the connection's event loop. A move for which there is no room never gets an answer. */
    void submit(PlayerMove move) {
        if (this.open.incrementAndGet() > CAPACITY) {
            this.open.decrementAndGet();
            this.refused.increment();
            return;
        }
        this.received.increment();
        this.inbox.add(move);
    }

    /** Server thread. Everything after the base's last move is worked out again. */
    void setBase(@Nullable MoveBase base) {
        this.base = base;
    }

    /** Server thread, once it is done with all moves up to this one. */
    void finish(long sequence) {
        this.handled = sequence;
    }

    /** For tests: every move that is worked out from now on passes this gate. Any thread. */
    void setGate(MoveGate gate) {
        this.gate = gate;
    }

    /** Any thread. The last move that, with all before it, waits for nothing but the server thread. */
    long ready() {
        return this.ready;
    }

    /** Any thread. Moves that were given to the turns. */
    long received() {
        return this.received.sum();
    }

    /** Any thread. Moves for which there was no room. */
    long refused() {
        return this.refused.sum();
    }

    /** Any thread. Answers that turns gave. */
    long solved() {
        return this.solved.sum();
    }

    /** Any thread. Moves that turns left to vanilla. */
    long left() {
        return this.left.sum();
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        // In this order: a base that is set later includes at least the moves that are dropped here.
        long handled = this.handled;
        MoveBase base = this.base;
        this.takeArrived();
        if (base != this.current) {
            this.current = base;
            this.start = base == null ? null : base.position();
            this.startSequence = base == null ? 0 : base.after();
        }
        this.dropHandled(handled);
        if (base == null) {
            return;
        }

        Vec3 from = this.start;
        long last = this.startSequence;
        long ready = this.ready;
        boolean inOrder = true;
        int attempts = 0;
        for (PlayerMove move : this.pending) {
            if (move.sequence() <= last) {
                continue;
            }

            Vec3 to = move.position();
            boolean follows = from != null && move.sequence() == last + 1;
            if (follows && to != null && move.settledFor != base && move.sequence() > this.handled) {
                if (attempts == MOVES_PER_TURN) {
                    handle.signal();
                    break;
                }
                attempts++;
                this.solve(move, base, from, to);
                // Without its terrain it stays open, and nobody hurries to what comes after it.
                inOrder &= move.settledFor == base;
            }
            if (inOrder) {
                ready = Math.max(ready, move.sequence());
            }
            from = end(move, last, from);
            last = move.sequence();
        }

        this.ready = ready;
        if (ready > this.handled) {
            this.readyMoves.announce();
        }
    }

    private void takeArrived() {
        PlayerMove move;
        while ((move = this.inbox.poll()) != null) {
            this.pending.add(move);
        }
    }

    private void dropHandled(long handled) {
        PlayerMove move;
        while ((move = this.pending.peek()) != null && move.sequence() <= handled) {
            this.pending.remove();
            this.open.decrementAndGet();
            if (move.sequence() > this.startSequence) {
                this.start = end(move, this.startSequence, this.start);
                this.startSequence = move.sequence();
            }
        }
    }

    /**
     * Where a move ends if it is accepted, or null if that isn't known.
     *
     * @param last the sequence of the move before it that {@code from} includes
     */
    private static @Nullable Vec3 end(PlayerMove move, long last, @Nullable Vec3 from) {
        if (move.position() != null) {
            return move.position();
        }
        return move.sequence() == last + 1 ? from : null;
    }

    private void solve(PlayerMove move, MoveBase base, Vec3 from, Vec3 to) {
        MoveResult result;
        this.plan.clear();
        try {
            result = this.solver.solve(base, from, to);
        } finally {
            // Otherwise it keeps the terrain alive that it read.
            this.plan.clear();
        }
        this.gate.solved(this.player);

        switch (result) {
            case SolvedMove answer -> {
                move.settledFor = base;
                move.setAnswer(answer);
                this.solved.increment();
            }
            case MoveResult.Unsolved.LEFT_TO_VANILLA -> {
                move.settledFor = base;
                this.left.increment();
            }
            case MoveResult.Unsolved.MISSING_TERRAIN -> {
                // The next turn tries again, which comes once the terrain is there.
            }
        }
    }

    @Override
    public String toString() {
        return "moves of " + this.player;
    }
}
