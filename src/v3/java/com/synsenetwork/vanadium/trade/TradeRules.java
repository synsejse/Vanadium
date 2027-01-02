package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.inventory.HeldStack;

import java.util.ArrayList;
import java.util.List;

/**
 * What vanilla does when a player selects an offer or takes its result: {@code MerchantMenu.tryMoveItems},
 * {@code MerchantMenu.quickMoveStack} and {@code MerchantResultSlot}. Only a result that fits in part is not traded, as
 * {@link ResultRoom} has it. Any worker.
 */
final class TradeRules {
    private TradeRules() {
    }

    static TradeResult decide(TradeRequest request, TradeTable table, MerchantStock stock) {
        return request.kind() == TradeRequest.Kind.SELECT
                ? select(request.offer(), table, stock)
                : take(request.kind() == TradeRequest.Kind.TAKE_ALL, table, stock);
    }

    private static TradeResult select(int offer, TradeTable table, MerchantStock stock) {
        if (offer >= stock.offers().size()) {
            return new TradeResult(List.of(), table, stock);
        }
        TradeOffer terms = stock.offers().get(offer);
        TradeDraft draft = new TradeDraft(table.slots());
        if (returnPayments(draft)) {
            draft.fillPayment(TradeTable.FIRST_PAYMENT, terms.first());
            if (terms.second() != null) {
                draft.fillPayment(TradeTable.SECOND_PAYMENT, terms.second());
            }
        }
        return new TradeResult(List.of(new TradeStep(table, offer, terms, draft.changes())),
                new TradeTable(draft.slots(), offer), stock);
    }

    /** False if something of them has no room. Then it stays, and nothing else is paid. */
    private static boolean returnPayments(TradeDraft draft) {
        boolean returned = true;
        for (int slot = TradeTable.FIRST_PAYMENT; slot <= TradeTable.SECOND_PAYMENT; slot++) {
            HeldStack payment = draft.get(slot);
            if (payment == null) {
                continue;
            }

            int left = draft.store(payment);
            if (left == payment.count()) {
                // Vanilla doesn't look at the other one then.
                return false;
            }
            draft.set(slot, left == 0 ? null : payment.withCount(left));
            returned &= left == 0;
        }
        return returned;
    }

    /** Each trade spends at least one item of a payment, so there are no more of them than a stack has items. */
    private static TradeResult take(boolean all, TradeTable table, MerchantStock stock) {
        List<TradeStep> steps = new ArrayList<>();
        TradeTable current = table;
        MerchantStock left = stock;
        int offer = left.offerFor(current);
        while (offer != MerchantStock.NO_OFFER) {
            TradeOffer terms = left.offers().get(offer);
            TradeDraft draft = new TradeDraft(current.slots());
            // Nothing is paid unless the whole result has room. The draft with a part of it is left behind.
            if (all ? draft.store(terms.result()) > 0 : !carry(terms.result(), draft)) {
                break;
            }

            steps.add(new TradeStep(current, offer, terms, draft.changes()));
            pay(terms, draft);
            current = new TradeTable(draft.slots(), current.selected());
            left = left.withUse(offer);
            if (!all) {
                break;
            }
            offer = left.offerFor(current);
            // As vanilla, which goes on for as long as the slot has the same item.
            if (offer != MerchantStock.NO_OFFER
                    && left.offers().get(offer).result().item().item() != terms.result().item().item()) {
                break;
            }
        }
        return new TradeResult(steps, current, left);
    }

    /** False if the cursor has something else, or no room for all of it. */
    private static boolean carry(HeldStack result, TradeDraft draft) {
        HeldStack carried = draft.get(TradeTable.CURSOR);
        if (carried == null) {
            draft.set(TradeTable.CURSOR, result);
            return true;
        }
        int count = carried.count() + result.count();
        if (carried.item() != result.item() || count > result.item().maxCount()) {
            return false;
        }
        draft.set(TradeTable.CURSOR, carried.withCount(count));
        return true;
    }

    private static void pay(TradeOffer terms, TradeDraft draft) {
        boolean inOrder = terms.isSatisfiedBy(draft.get(TradeTable.FIRST_PAYMENT),
                draft.get(TradeTable.SECOND_PAYMENT));
        draft.pay(inOrder ? TradeTable.FIRST_PAYMENT : TradeTable.SECOND_PAYMENT, terms.firstCount());
        draft.pay(inOrder ? TradeTable.SECOND_PAYMENT : TradeTable.FIRST_PAYMENT, terms.secondCount());
    }
}
