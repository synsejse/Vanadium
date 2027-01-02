package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.menu.SlotChange;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.synsenetwork.vanadium.trade.TradeFixture.LAST_SLOT;
import static com.synsenetwork.vanadium.trade.TradeFixture.STACK;
import static com.synsenetwork.vanadium.trade.TradeFixture.books;
import static com.synsenetwork.vanadium.trade.TradeFixture.bread;
import static com.synsenetwork.vanadium.trade.TradeFixture.breadOffer;
import static com.synsenetwork.vanadium.trade.TradeFixture.count;
import static com.synsenetwork.vanadium.trade.TradeFixture.dirt;
import static com.synsenetwork.vanadium.trade.TradeFixture.dirtOffer;
import static com.synsenetwork.vanadium.trade.TradeFixture.emeralds;
import static com.synsenetwork.vanadium.trade.TradeFixture.emptyTable;
import static com.synsenetwork.vanadium.trade.TradeFixture.filled;
import static com.synsenetwork.vanadium.trade.TradeFixture.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TradeRulesTest {
    private static final int FIRST = TradeTable.FIRST_PAYMENT;
    private static final int SECOND = TradeTable.SECOND_PAYMENT;
    private static final int START = TradeTable.INVENTORY_START;
    private static final int CURSOR = TradeTable.CURSOR;

    /** Dirt for books and emeralds, and then bread for emeralds. */
    private static final int DIRT = 0;
    private static final int BREAD = 1;
    private static final MerchantStock STOCK =
            new MerchantStock(List.of(dirtOffer(2, 12), breadOffer(3, 2, 0, 4)));

    private static TradeResult select(int offer, TradeTable table) {
        return TradeRules.decide(TradeRequest.select(offer), table, STOCK);
    }

    @Test
    void aSelectedOfferTakesUpToAStackFromTheStartOfTheInventory() {
        TradeTable table = with(with(with(emptyTable(), START, emeralds(40)), START + 5, emeralds(40)),
                START + 9, emeralds(7));
        TradeResult result = select(BREAD, table);

        assertEquals(emeralds(STACK), result.table().get(FIRST));
        assertNull(result.table().get(START));
        assertEquals(emeralds(16), result.table().get(START + 5));
        assertEquals(emeralds(7), result.table().get(START + 9));
        assertEquals(BREAD, result.table().selected());
        assertSame(STOCK, result.stock());
        // The payment goes through the same amounts as in vanilla, whose merchant reacts to each.
        assertEquals(List.of(emeralds(40), emeralds(STACK)), result.steps().getFirst().changes().stream()
                .filter(change -> change.slot() == FIRST).map(SlotChange::after).toList());
    }

    @Test
    void aSelectedOfferPutsTheOldPaymentBackFirst() {
        TradeTable table = with(with(with(emptyTable(), FIRST, bread(5)), SECOND, emeralds(4)), START, books(3));
        TradeTable after = select(DIRT, table).table();
        assertEquals(bread(5), after.get(LAST_SLOT));
        assertNull(after.get(LAST_SLOT - 1));
        assertEquals(emeralds(4), after.get(FIRST));
        assertEquals(books(3), after.get(SECOND));
    }

    @Test
    void anOldPaymentWithoutRoomStays() {
        TradeTable table = filled(with(with(emptyTable(), FIRST, bread(5)), START, emeralds(9)), dirt(STACK));
        TradeResult result = select(BREAD, table);
        assertSame(table.slots(), result.table().slots());
        assertEquals(1, result.steps().size());

        // A part of it fits, but nothing is paid as long as the rest is there.
        TradeTable tight = filled(with(with(with(emptyTable(), FIRST, bread(5)), START, emeralds(9)), START + 1,
                bread(STACK - 2)), dirt(STACK));
        TradeTable after = select(BREAD, tight).table();
        assertEquals(bread(3), after.get(FIRST));
        assertEquals(bread(STACK), after.get(START + 1));
        assertEquals(emeralds(9), after.get(START));
    }

    @Test
    void anOfferThatIsGoneIsVanillas() {
        assertTrue(select(2, emptyTable()).steps().isEmpty());
    }

    @Test
    void aTradeSpendsThePriceOnce() {
        TradeTable table = with(emptyTable(), FIRST, emeralds(10));
        TradeResult result = TradeRules.decide(TradeRequest.TAKE, table, STOCK);
        assertEquals(1, result.steps().size());
        assertEquals(emeralds(7), result.table().get(FIRST));
        assertEquals(bread(2), result.table().get(CURSOR));
        assertEquals(1, result.stock().offers().get(BREAD).uses());
        assertEquals(0, result.stock().offers().get(DIRT).uses());
        assertEquals(0, STOCK.offers().get(BREAD).uses());
    }

    @Test
    void twoItemsCanLieEitherWayRound() {
        for (int emeraldSlot = FIRST; emeraldSlot <= SECOND; emeraldSlot++) {
            TradeTable table = with(with(emptyTable(), emeraldSlot, emeralds(5)), SECOND - emeraldSlot, books(1));
            TradeTable after = TradeRules.decide(TradeRequest.TAKE, table, STOCK).table();
            assertEquals(emeralds(3), after.get(emeraldSlot));
            assertNull(after.get(SECOND - emeraldSlot));
            assertEquals(dirt(1), after.get(CURSOR));
        }
    }

    /** Offer 0 stands for any, but another one only for itself. */
    @Test
    void onlyTheSelectedOfferCounts() {
        TradeTable table = with(with(emptyTable(), FIRST, emeralds(5)), SECOND, books(1));
        TradeTable selected = new TradeTable(table.slots(), BREAD);
        assertTrue(TradeRules.decide(TradeRequest.TAKE, selected, STOCK).steps().isEmpty());
    }

    @Test
    void nothingIsSpentWithoutStockPaymentOrRoomOnTheCursor() {
        TradeTable paid = with(emptyTable(), FIRST, emeralds(10));
        MerchantStock soldOut = new MerchantStock(List.of(breadOffer(3, 2, 4, 4)));
        List<TradeResult> results = List.of(TradeRules.decide(TradeRequest.TAKE, paid, soldOut),
                TradeRules.decide(TradeRequest.TAKE, with(paid, FIRST, emeralds(2)), STOCK),
                TradeRules.decide(TradeRequest.TAKE, with(paid, CURSOR, dirt(1)), STOCK),
                TradeRules.decide(TradeRequest.TAKE, with(paid, CURSOR, bread(STACK - 1)), STOCK),
                TradeRules.decide(TradeRequest.TAKE_ALL, filled(paid, dirt(STACK)), STOCK));
        for (TradeResult result : results) {
            assertTrue(result.steps().isEmpty());
        }
        assertEquals(bread(STACK), TradeRules.decide(TradeRequest.TAKE, with(paid, CURSOR, bread(STACK - 2)), STOCK)
                .table().get(CURSOR));
    }

    @Test
    void takingAllEndsWithTheStock() {
        TradeTable table = with(emptyTable(), FIRST, emeralds(20));
        TradeResult result = TradeRules.decide(TradeRequest.TAKE_ALL, table, STOCK);
        assertEquals(4, result.steps().size());
        assertEquals(emeralds(8), result.table().get(FIRST));
        assertEquals(bread(8), result.table().get(LAST_SLOT));
        assertTrue(result.stock().offers().get(BREAD).isOutOfStock());
        for (int i = 0; i < result.steps().size(); i++) {
            assertEquals(emeralds(20 - 3 * i), result.steps().get(i).before().get(FIRST));
            assertEquals(i, result.steps().get(i).terms().uses());
        }
    }

    @Test
    void takingAllEndsWithThePayment() {
        TradeResult result =
                TradeRules.decide(TradeRequest.TAKE_ALL, with(emptyTable(), FIRST, emeralds(8)), STOCK);
        assertEquals(2, result.steps().size());
        assertEquals(emeralds(2), result.table().get(FIRST));
    }

    /** The third result would only fit in part, and so it is not paid. */
    @Test
    void takingAllEndsWithTheLastResultThatFits() {
        TradeTable table = filled(with(with(emptyTable(), FIRST, emeralds(20)), START, bread(STACK - 5)),
                dirt(STACK));
        TradeResult result = TradeRules.decide(TradeRequest.TAKE_ALL, table, STOCK);
        assertEquals(2, result.steps().size());
        assertEquals(bread(STACK - 1), result.table().get(START));
        assertEquals(14, count(result.table(), emeralds(1)));
        assertEquals(2, result.stock().offers().get(BREAD).uses());
    }

    @Test
    void aResultThatOnlyFitsInPartIsNotPaid() {
        TradeTable table = filled(with(with(emptyTable(), FIRST, emeralds(20)), START, bread(STACK - 1)),
                dirt(STACK));
        TradeResult result = TradeRules.decide(TradeRequest.TAKE_ALL, table, STOCK);
        assertTrue(result.steps().isEmpty());
        assertSame(table.slots(), result.table().slots());
        assertSame(STOCK, result.stock());

        // Two stacks can have room for it together.
        TradeTable split = with(table, START + 1, bread(STACK - 1));
        TradeTable after = TradeRules.decide(TradeRequest.TAKE_ALL, split, STOCK).table();
        assertEquals(bread(STACK), after.get(START));
        assertEquals(bread(STACK), after.get(START + 1));
        assertEquals(emeralds(17), after.get(FIRST));
    }
}
