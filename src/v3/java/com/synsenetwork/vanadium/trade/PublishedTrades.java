package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;

/**
 * The published sessions of one level's players with its merchants. The live menus get each player's requests in the
 * order of their packets. Knows nothing of a live world, so that tests need none. Host, except {@link #progress}.
 *
 * <p>A request ends here once, when it is taken from its player's open ones, and only then can it reach the live menu
 * and merchant. It waits for no turn: one that is late is vanilla's, and what its turn publishes afterwards is left
 * behind in a session that nobody uses any more.
 *
 * <p>The host only writes a session without open requests, so it never competes with a turn.
 */
final class PublishedTrades implements AutoCloseable {
    /** After so many calls of {@link #settle} vanilla works a request out. A turn has two whole ticks. */
    static final int MAX_OPEN_TICKS = 3;

    /** Only a save cut that begins meanwhile, or a turn that is too late, makes the host plan again. */
    private static final int ATTEMPTS = 4;

    private final int dimension;
    private final Publications publications;
    private final Slots slots;
    private final Publisher publisher;
    private final TurnPool turns;
    private final Plan plan;

    private final Map<UUID, TraderTurn> traders = new HashMap<>();

    /** Those with open requests. */
    private final Set<TraderTurn> busy = new LinkedHashSet<>();

    /** Slots whose content could not be taken away yet. */
    private final ArrayDeque<Slot<?>> unretired = new ArrayDeque<>();

    /** Of the requests that come from now on. */
    private TradeGate gate = TradeGate.OPEN;

    private long ticks;
    private long lastNumber;
    private boolean closed;

    private final LongAdder submitted = new LongAdder();
    private final LongAdder decided = new LongAdder();
    private final LongAdder retried = new LongAdder();
    private final LongAdder installed = new LongAdder();
    private final LongAdder handedOver = new LongAdder();
    private final LongAdder dropped = new LongAdder();

    PublishedTrades(int dimension, Publications publications, Publisher publisher, TurnPool turns) {
        this.dimension = dimension;
        this.publications = publications;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.turns = turns;
        this.plan = publications.newPlan();
    }

    /** For tests: every request from now on passes this gate. */
    void setGate(TradeGate gate) {
        this.gate = gate;
    }

    /** Gives a player turns. Null if the pool has no room. */
    @Nullable TraderTurn join(UUID id) {
        if (this.traders.containsKey(id)) {
            throw new IllegalStateException(id + " has turns already");
        }

        TraderTurn trader = new TraderTurn(id, this.publications, this.decided, this.retried);
        int home = Math.floorMod(id.hashCode(), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.PLAYER, home, trader);
        if (handle == null) {
            return null;
        }
        trader.begin(handle);
        this.traders.put(id, trader);
        return trader;
    }

    /**
     * Opens a request. False if vanilla has to do it, after this player's open ones: there are too many of those, they
     * are in another menu, or what is published of this one is wrong.
     *
     * @param menu the live menu, which is only compared
     */
    boolean submit(TraderTurn trader, Object menu, TradeRequest request, TradeHost host) {
        if (this.closed || !trader.hasRoom()) {
            return false;
        }
        TradeSession session = trader.session;
        if (session == null || session.menu != menu || session.broken) {
            if (!trader.open.isEmpty()) {
                return false;
            }
            this.release(trader);
            session = this.openSession(menu);
            trader.session = session;
        }
        // While requests are open the published state is ahead of the live one.
        if (trader.open.isEmpty() && !this.capture(session, host)) {
            return false;
        }

        this.busy.add(trader);
        this.submitted.increment();
        trader.submit(new OpenTrade(request, session, this.ticks, this.gate, host));
        return true;
    }

    private TradeSession openSession(Object menu) {
        long number = ++this.lastNumber;
        return new TradeSession(menu, this.slots.slot(new SlotKey<>(this.dimension, TradeTable.KIND, number)),
                this.slots.slot(new SlotKey<>(this.dimension, MerchantStock.KIND, number)));
    }

    /** Publishes what the live menu and merchant have, if that is anything else. False if that didn't work. */
    private boolean capture(TradeSession session, TradeHost host) {
        TradeTable table = host.table(session.table.observe().value());
        MerchantStock stock = host.stock();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            this.put(session.table, table);
            this.put(session.stock, stock);
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    private <T> void put(Slot<T> slot, T value) {
        Image<T> image = this.plan.require(slot);
        if (!image.isPresent()) {
            this.plan.create(image, value);
        } else if (!value.equals(image.value())) {
            this.plan.update(image, value);
        }
    }

    /** Ends the requests that are decided, each player's in their order, and those that took too long. */
    void settle() {
        this.ticks++;
        this.retryRetirements();

        for (TraderTurn trader : List.copyOf(this.busy)) {
            OpenTrade trade;
            while ((trade = trader.open.peek()) != null
                    && (trade.isDue() || this.ticks - trade.openedTick >= MAX_OPEN_TICKS)) {
                trader.open.remove();
                this.end(trade);
            }
            if (trader.open.isEmpty()) {
                this.busy.remove(trader);
            }
        }
    }

    /** Ends all open requests of a player now, decided or not. Before anything of theirs that depends on them. */
    void settleAll(TraderTurn trader) {
        OpenTrade trade;
        // One at a time: a trade can have consequences that end the others, such as a reward that closes the menu.
        while ((trade = trader.open.poll()) != null) {
            this.end(trade);
        }
        this.busy.remove(trader);
    }

    /** The only place where a request reaches the live menu. It is no longer among the open ones. */
    private void end(OpenTrade trade) {
        TradeResult result = trade.session.broken ? null : trade.result;
        if (trade.host.land(result)) {
            this.installed.increment();
        } else {
            this.handedOver.increment();
            // A turn may still publish a request that went another way.
            this.retire(trade.session);
        }
    }

    /** Ends the player's open requests and lets go of the menu. When it closes, while it is still the live one. */
    void closeMenu(TraderTurn trader) {
        this.settleAll(trader);
        this.release(trader);
    }

    private void release(TraderTurn trader) {
        TradeSession session = trader.session;
        trader.session = null;
        if (session != null) {
            this.retire(session);
        }
    }

    /** Ends the turns of a player who left the level. What is open doesn't happen. */
    void leave(TraderTurn trader) {
        trader.endTurns();
        this.traders.remove(trader.id);
        this.busy.remove(trader);
        this.dropped.add(trader.open.size());
        trader.open.clear();
        this.release(trader);
    }

    /**
     * Ends all open requests, decided or not. What is published goes with the server, whose publisher may be of no use
     * any more. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        try {
            for (TraderTurn trader : List.copyOf(this.busy)) {
                this.settleAll(trader);
            }
        } finally {
            for (TraderTurn trader : List.copyOf(this.traders.values())) {
                this.leave(trader);
            }
            this.unretired.clear();
        }
    }

    /** Any thread. */
    TradeProgress progress() {
        return new TradeProgress(this.submitted.sum(), this.decided.sum(), this.retried.sum(), this.installed.sum(),
                this.handedOver.sum(), this.dropped.sum());
    }

    /** Breaks the session, and leaves nothing in its slots, now or in a later tick. Again, it does nothing. */
    private void retire(TradeSession session) {
        if (session.broken) {
            return;
        }
        session.broken = true;
        if (!this.closed) {
            this.unretired.add(session.table);
            this.unretired.add(session.stock);
            this.retryRetirements();
        }
    }

    private void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            Slot<?> slot = this.unretired.remove();
            if (!this.tryRetire(slot)) {
                this.unretired.add(slot);
            }
        }
    }

    private boolean tryRetire(Slot<?> slot) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<?> image = this.plan.require(slot);
            if (image.isPresent()) {
                this.plan.retire(image);
            }
            if (this.publish()) {
                // Not while a late turn has a claim on it, which comes to nothing.
                return this.slots.forget(slot);
            }
        }
        return false;
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        this.plan.clear();
        return applied;
    }
}
