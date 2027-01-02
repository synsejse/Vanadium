package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnPool;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static com.synsenetwork.vanadium.trade.TradeFixture.bread;
import static com.synsenetwork.vanadium.trade.TradeFixture.breadOffer;
import static com.synsenetwork.vanadium.trade.TradeFixture.count;
import static com.synsenetwork.vanadium.trade.TradeFixture.dirt;
import static com.synsenetwork.vanadium.trade.TradeFixture.emeralds;
import static com.synsenetwork.vanadium.trade.TradeFixture.emptyTable;
import static com.synsenetwork.vanadium.trade.TradeFixture.filled;
import static com.synsenetwork.vanadium.trade.TradeFixture.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. Its live menus and merchants are plain values, set by a request that lands. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PublishedTradesTest {
    private static final int DIMENSION = 0;
    private static final int WORKERS = 2;

    private static final int FIRST = TradeTable.FIRST_PAYMENT;
    private static final int CURSOR = TradeTable.CURSOR;
    private static final int START = TradeTable.INVENTORY_START;

    private static final int PRICE = 3;
    private static final int LOAVES = 2;
    private static final int MAX_USES = 4;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final PublishedTrades trades = new PublishedTrades(DIMENSION, this.publications,
            this.publications.publisher(WORKERS), this.pool);

    /** Lets go of the turns that a gate holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void noTurnFailed() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    /** With 20 emeralds, and a merchant who sells bread. */
    private final class LiveTrader {
        /** Each at home on another worker, so that one that is held doesn't keep the other waiting for a thief. */
        private final UUID id;
        private final TraderTurn turn;
        private Object menu = new Object();
        private TradeTable table = with(emptyTable(), START, emeralds(20));
        private MerchantStock stock = new MerchantStock(List.of(breadOffer(PRICE, LOAVES, 0, MAX_USES)));
        private boolean outOfReach;

        private LiveTrader(int home) {
            this.id = new UUID(0, home);
            this.turn = Objects.requireNonNull(trades.join(this.id));
        }

        private boolean request(TradeRequest request) {
            return trades.submit(this.turn, this.menu, request, new PlainTrade(this, this.menu, request));
        }

        private boolean select() {
            return this.request(TradeRequest.select(0));
        }

        private boolean take() {
            return this.request(TradeRequest.TAKE);
        }

        private int emeraldsLeft() {
            return count(this.table, emeralds(1));
        }

        private int loaves() {
            return count(this.table, bread(1));
        }
    }

    /** Vanilla's handler on plain values: with the result if all is as it has it, else from what is there. */
    private record PlainTrade(LiveTrader trader, Object menu, TradeRequest request) implements TradeHost {
        @Override
        public TradeTable table(@Nullable TradeTable published) {
            return this.trader.table;
        }

        @Override
        public MerchantStock stock() {
            return this.trader.stock;
        }

        @Override
        public boolean land(@Nullable TradeResult result) {
            if (this.trader.outOfReach || this.trader.menu != this.menu) {
                return false;
            }
            boolean isCurrent = result != null && !result.steps().isEmpty() && this.isCurrent(result.steps());
            TradeResult used = isCurrent ? result
                    : TradeRules.decide(this.request, this.trader.table, this.trader.stock);
            this.trader.table = used.table();
            this.trader.stock = used.stock();
            return isCurrent;
        }

        /** Nothing comes between the steps here, so the first one is enough for the slots. */
        private boolean isCurrent(List<TradeStep> steps) {
            TradeStep first = steps.getFirst();
            for (int slot = 0; slot < TradeTable.SIZE; slot++) {
                if (!Objects.equals(first.before().get(slot), this.trader.table.get(slot))) {
                    return false;
                }
            }
            return first.terms().equals(this.trader.stock.offers().get(first.offer()));
        }
    }

    /** Until turns have decided so many requests since the start, which the live menus don't know of yet. */
    private void awaitDecided(int requests) {
        await(() -> this.trades.progress().decided() == requests, "a request was not decided");
    }

    private void assertEnded(int installed, int handedOver, int dropped) {
        TradeProgress progress = this.trades.progress();
        assertEquals(installed, progress.installed(), "installed");
        assertEquals(handedOver, progress.handedOver(), "handed over");
        assertEquals(dropped, progress.dropped(), "dropped");
        assertEquals(progress.submitted(), progress.finished());
    }

    private void assertNothingPublished(int sessions) {
        for (int i = 1; i <= sessions; i++) {
            assertNull(this.publications.slots().find(DIMENSION, TradeTable.KIND, 0, i), "a table is left");
            assertNull(this.publications.slots().find(DIMENSION, MerchantStock.KIND, 0, i), "a stock is left");
        }
    }

    /** Holds every turn of this trader until {@link #release}. The latch opens with the first. */
    private CountDownLatch hold(LiveTrader trader) {
        CountDownLatch held = new CountDownLatch(1);
        this.trades.setGate(decided -> {
            if (decided.equals(trader.id)) {
                held.countDown();
                await(this.release);
            }
        });
        return held;
    }

    /** The second is worked out on top of the first before that is live. */
    @Test
    void aTradeFollowsItsOfferWithoutWaitingForTheHost() {
        LiveTrader trader = new LiveTrader(0);
        assertTrue(trader.select());
        assertTrue(trader.take());
        this.awaitDecided(2);
        assertEquals(emeralds(20), trader.table.get(START));
        assertEquals(0, trader.stock.offers().getFirst().uses());

        this.trades.settle();
        this.trades.settle();
        assertEquals(emeralds(17), trader.table.get(FIRST));
        assertEquals(bread(LOAVES), trader.table.get(CURSOR));
        assertEquals(1, trader.stock.offers().getFirst().uses());
        this.assertEnded(2, 0, 0);

        this.trades.closeMenu(trader.turn);
        this.assertNothingPublished(1);
    }

    /** The held one is vanilla's after a while. Its turn goes on afterwards, and finds nothing left to do. */
    @Test
    void aHeldTradeHoldsUpNobodyAndCannotApplyLater() {
        LiveTrader slow = new LiveTrader(0);
        LiveTrader fast = new LiveTrader(1);
        CountDownLatch held = this.hold(slow);
        slow.select();
        slow.take();
        await(held, "the turn was not held");

        fast.select();
        fast.take();
        this.awaitDecided(2);
        this.trades.settle();
        assertEquals(LOAVES, fast.loaves());
        assertEquals(0, slow.loaves());

        for (int i = 1; i < PublishedTrades.MAX_OPEN_TICKS; i++) {
            this.trades.settle();
        }
        assertEquals(LOAVES, slow.loaves());
        assertEquals(20 - PRICE, slow.emeraldsLeft());
        this.assertEnded(2, 2, 0);

        this.release.countDown();
        await(() -> this.trades.progress().retried() == 1, "the held turn published after its request had ended");
        assertTrue(slow.take());
        this.awaitDecided(3);
        this.trades.settle();
        assertEquals(2 * LOAVES, slow.loaves());
        assertEquals(20 - 2 * PRICE, slow.emeraldsLeft());
        this.assertEnded(3, 2, 0);
    }

    private LiveTrader decideOne(TradeRequest request) {
        LiveTrader trader = new LiveTrader(0);
        trader.select();
        this.awaitDecided(1);
        this.trades.settle();
        trader.request(request);
        this.awaitDecided(2);
        return trader;
    }

    @Test
    void soldOutMeanwhileNothingIsSpent() {
        LiveTrader trader = this.decideOne(TradeRequest.TAKE);
        trader.stock = new MerchantStock(List.of(breadOffer(PRICE, LOAVES, MAX_USES, MAX_USES)));
        this.trades.settle();
        assertEquals(20, trader.emeraldsLeft());
        assertEquals(0, trader.loaves());
        this.assertEnded(1, 1, 0);
    }

    @Test
    void thePriceIsTheCurrentOne() {
        LiveTrader trader = this.decideOne(TradeRequest.TAKE);
        trader.stock = new MerchantStock(List.of(breadOffer(2 * PRICE, LOAVES, 0, MAX_USES)));
        this.trades.settle();
        assertEquals(20 - 2 * PRICE, trader.emeraldsLeft());
        assertEquals(LOAVES, trader.loaves());
        this.assertEnded(1, 1, 0);
    }

    @Test
    void anInventoryThatFilledUpTakesNothing() {
        LiveTrader trader = this.decideOne(TradeRequest.TAKE_ALL);
        trader.table = filled(trader.table, dirt(TradeFixture.STACK));
        this.trades.settle();
        assertEquals(20, trader.emeraldsLeft());
        assertEquals(0, trader.loaves());
        this.assertEnded(1, 1, 0);
    }

    /** All trades were decided with room. Then there is some for one whole result and a half. */
    @Test
    void withLessRoomMeanwhileOnlyWholeResultsArePaid() {
        LiveTrader trader = this.decideOne(TradeRequest.TAKE_ALL);
        int before = TradeFixture.STACK - LOAVES - 1;
        trader.table = filled(with(trader.table, START, bread(before)), dirt(TradeFixture.STACK));
        this.trades.settle();
        assertEquals(20 - PRICE, trader.emeraldsLeft());
        assertEquals(before + LOAVES, trader.loaves());
        assertEquals(1, trader.stock.offers().getFirst().uses());
        this.assertEnded(1, 1, 0);
    }

    /** The turn is late, so the host goes by the room there is at the end, and the turn's result comes to nothing. */
    @Test
    void aLateTurnCannotPayForAPartOfAResult() {
        LiveTrader trader = this.decideOne(TradeRequest.select(0));
        this.trades.settle();
        CountDownLatch held = this.hold(trader);
        trader.request(TradeRequest.TAKE_ALL);
        await(held, "the turn was not held");
        int before = TradeFixture.STACK - 1;
        trader.table = filled(with(trader.table, START, bread(before)), dirt(TradeFixture.STACK));
        for (int i = 0; i < PublishedTrades.MAX_OPEN_TICKS; i++) {
            this.trades.settle();
        }
        this.assertEnded(2, 1, 0);

        this.release.countDown();
        await(() -> this.trades.progress().retried() == 1, "the held turn published after its request had ended");
        this.trades.settle();
        assertEquals(20, trader.emeraldsLeft());
        assertEquals(before, trader.loaves());
        assertEquals(0, trader.stock.offers().getFirst().uses());
    }

    @Test
    void outOfReachNothingIsTraded() {
        LiveTrader trader = this.decideOne(TradeRequest.TAKE);
        trader.outOfReach = true;
        this.trades.settle();
        assertEquals(20, trader.emeraldsLeft());
        assertEquals(0, trader.loaves());
        this.assertEnded(1, 1, 0);

        // What the turn had published of it is gone.
        trader.outOfReach = false;
        trader.take();
        this.awaitDecided(3);
        this.trades.settle();
        assertEquals(20 - PRICE, trader.emeraldsLeft());
        assertEquals(LOAVES, trader.loaves());
        this.assertEnded(2, 1, 0);
    }

    /** What was decided on top of a trade that went another way goes to vanilla with it. */
    @Test
    void behindAChangedTradeTheOthersStartAnew() {
        LiveTrader trader = this.decideOne(TradeRequest.TAKE);
        trader.take();
        this.awaitDecided(3);
        trader.stock = new MerchantStock(List.of(breadOffer(PRICE, LOAVES, MAX_USES - 1, MAX_USES)));
        this.trades.settle();
        assertEquals(20 - PRICE, trader.emeraldsLeft());
        assertEquals(LOAVES, trader.loaves());
        this.assertEnded(1, 2, 0);
    }

    @Test
    void aMenuThatClosesCarriesOutWhatIsOpen() {
        LiveTrader trader = new LiveTrader(0);
        CountDownLatch held = this.hold(trader);
        trader.select();
        trader.take();
        await(held, "the turn was not held");
        this.trades.closeMenu(trader.turn);
        assertEquals(20 - PRICE, trader.emeraldsLeft());
        assertEquals(LOAVES, trader.loaves());
        this.assertEnded(0, 2, 0);

        this.release.countDown();
        await(() -> this.trades.progress().retried() == 1, "the turn published after its request had ended");
        this.trades.settle();
        assertEquals(LOAVES, trader.loaves());
        this.assertNothingPublished(1);
    }

    @Test
    void openRequestsAreInOneMenu() {
        LiveTrader trader = new LiveTrader(0);
        trader.select();
        this.awaitDecided(1);
        Object first = trader.menu;
        trader.menu = new Object();
        assertFalse(trader.take());
        trader.menu = first;
        this.trades.closeMenu(trader.turn);

        trader.menu = new Object();
        assertTrue(trader.take());
        this.awaitDecided(2);
        this.trades.settle();
        assertEquals(LOAVES, trader.loaves());
        this.assertEnded(2, 0, 0);
    }

    @Test
    void aStuckTurnTakesNoMoreThanItsShare() {
        LiveTrader trader = new LiveTrader(0);
        CountDownLatch held = this.hold(trader);
        for (int i = 0; i < TraderTurn.MAX_OPEN; i++) {
            assertTrue(trader.select());
        }
        await(held, "the turn was not held");
        assertFalse(trader.select());

        // They have ended, but the turn still has them.
        this.trades.settleAll(trader.turn);
        assertFalse(trader.select());
        this.assertEnded(0, TraderTurn.MAX_OPEN, 0);
    }

    @Test
    void whoLeavesSpendsNothing() {
        LiveTrader gone = this.decideOne(TradeRequest.TAKE);
        this.trades.leave(gone.turn);
        this.trades.settle();
        assertEquals(20, gone.emeraldsLeft());
        assertEquals(0, gone.loaves());
        this.assertEnded(1, 0, 1);
        this.assertNothingPublished(1);
    }

    @Test
    void closingCarriesOutWhatIsOpen() {
        LiveTrader trader = this.decideOne(TradeRequest.TAKE);
        this.trades.close();
        this.trades.close();
        assertEquals(LOAVES, trader.loaves());
        assertFalse(trader.take());
        this.assertEnded(2, 0, 0);
    }

    /** With prices, restocking and distance that change between any two requests. */
    @Test
    void everyLoafIsPaidForOnce() {
        for (int seed = 0; seed < 20; seed++) {
            Random random = new Random(seed);
            LiveTrader trader = new LiveTrader(seed);
            // At one emerald a loaf, whatever else changes, both together stay the same.
            trader.stock = new MerchantStock(List.of(breadOffer(LOAVES, LOAVES, 0, MAX_USES)));
            for (int step = 0; step < 300; step++) {
                switch (random.nextInt(9)) {
                    case 0, 1 -> this.trades.settle();
                    case 2 -> trader.outOfReach = !trader.outOfReach;
                    case 3 -> {
                        int loaves = 1 + random.nextInt(LOAVES);
                        trader.stock = new MerchantStock(
                                List.of(breadOffer(loaves, loaves, random.nextInt(MAX_USES + 1), MAX_USES)));
                    }
                    case 4 -> this.trades.closeMenu(trader.turn);
                    case 5 -> trader.select();
                    case 6 -> trader.request(TradeRequest.TAKE_ALL);
                    default -> trader.take();
                }
                assertEquals(20, trader.emeraldsLeft() + trader.loaves(), "with seed " + seed);
            }
            this.trades.leave(trader.turn);
            TradeProgress progress = this.trades.progress();
            assertEquals(progress.submitted(), progress.finished());
        }
    }
}
