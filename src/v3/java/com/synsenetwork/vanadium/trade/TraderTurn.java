package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * One player's requests to the merchants of one level. A turn works them out in their order, each with a plan of its
 * own that has both the player and the merchant, from published state alone. {@link PublishedTrades} gives it requests
 * and ends them.
 */
final class TraderTurn implements Turn {
    /** Requests that are open, and likewise those that no turn has looked at, at a time. Chosen, not measured. */
    static final int MAX_OPEN = 16;

    final UUID id;

    private final Publications publications;
    private final LongAdder decided;
    private final LongAdder retried;

    /** The turn's. */
    private final Plan plan;

    private final Queue<OpenTrade> inbox = new ConcurrentLinkedQueue<>();

    /** At least as many as are in {@link #inbox}. Only the host adds to it. */
    private final AtomicInteger queued = new AtomicInteger();

    /** The rest is the host's. */
    private @Nullable TurnHandle handle;

    /** Null if none is published. */
    @Nullable TradeSession session;

    /** What hasn't ended, oldest first. */
    final ArrayDeque<OpenTrade> open = new ArrayDeque<>();

    /**
     * @param decided counts published requests
     * @param retried counts attempts that failed
     */
    TraderTurn(UUID id, Publications publications, LongAdder decided, LongAdder retried) {
        this.id = id;
        this.publications = publications;
        this.decided = decided;
        this.retried = retried;
        this.plan = publications.newPlan();
    }

    /** Host, once, before the first request. */
    void begin(TurnHandle handle) {
        this.handle = handle;
    }

    /** Host. A turn that is stuck can hold as many requests that have ended meanwhile. */
    boolean hasRoom() {
        return this.open.size() < MAX_OPEN && this.queued.get() < MAX_OPEN;
    }

    /** Host, if there {@linkplain #hasRoom is room}. */
    void submit(OpenTrade trade) {
        this.open.add(trade);
        this.queued.incrementAndGet();
        this.inbox.add(trade);
        Objects.requireNonNull(this.handle).signal();
    }

    /** Host. No turn begins after this. */
    void endTurns() {
        Objects.requireNonNull(this.handle).retire();
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        // A request arriving during this turn signals the next one.
        for (int remaining = this.queued.get(); remaining > 0; remaining--) {
            OpenTrade trade = this.inbox.peek();
            if (trade == null) {
                return;
            }
            boolean settled = this.decide(trade, worker);
            // Lets go of the images.
            this.plan.clear();
            if (!settled) {
                this.retried.increment();
                handle.signal();
                return;
            }

            this.inbox.remove();
            this.queued.decrementAndGet();
        }
    }

    /** One attempt. False if nothing was published and it has to be made again. */
    private boolean decide(OpenTrade open, int worker) {
        this.plan.clear();
        Image<TradeTable> table = this.plan.require(open.session.table);
        Image<MerchantStock> stock = this.plan.require(open.session.stock);
        if (!table.isPresent() || !stock.isPresent()) {
            // The host has ended the request, and nobody brings the session back.
            return true;
        }

        TradeResult result = TradeRules.decide(open.request, Objects.requireNonNull(table.value()),
                Objects.requireNonNull(stock.value()));
        if (result.table() != table.value()) {
            this.plan.update(table, result.table());
        }
        if (result.stock() != stock.value()) {
            this.plan.update(stock, result.stock());
        }
        open.gate.decided(this.id);

        if (this.publications.publisher(worker).publish(this.plan) == PublishResult.RETRY) {
            return false;
        }
        open.result = result;
        this.decided.increment();
        return true;
    }

    @Override
    public String toString() {
        return "trades of " + this.id;
    }
}
