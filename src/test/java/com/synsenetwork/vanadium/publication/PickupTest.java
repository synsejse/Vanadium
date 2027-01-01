package com.synsenetwork.vanadium.publication;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two players and one drop, as the v3 design has it: a partial pickup, a remainder and a receipt per input. */
final class PickupTest {
    /**
     * @param lastInput the latest input that was settled
     * @param lastMoved what it moved, for the same input sent again
     */
    private record Inventory(int items, int room, long lastInput, int lastMoved) {
    }

    private static final Kind<Inventory> INVENTORY = Kind.saved(1, "inventory");
    private static final Kind<Integer> DROP = Kind.saved(2, "drop");
    private static final SlotKey<Integer> DROP_KEY = new SlotKey<>(0, DROP, 1);

    private final StepPauses pauses = new StepPauses();
    private final Publications publications = new Publications(2, 2, 4, this.pauses);
    private final Slots slots = this.publications.slots();

    private static SlotKey<Inventory> inventoryKey(int player) {
        return new SlotKey<>(0, INVENTORY, player);
    }

    private void start(int firstRoom, int secondRoom, int dropped) {
        Plan plan = this.publications.newPlan();
        plan.create(plan.require(this.slots.slot(inventoryKey(0))), new Inventory(0, firstRoom, 0, 0));
        plan.create(plan.require(this.slots.slot(inventoryKey(1))), new Inventory(0, secondRoom, 0, 0));
        assertEquals(PublishResult.APPLIED, this.publications.publisher(0).publish(plan));
        plan.clear();
        plan.create(plan.require(this.slots.slot(DROP_KEY)), dropped);
        assertEquals(PublishResult.APPLIED, this.publications.publisher(0).publish(plan));
    }

    /** @param dropLife the drop that the player touched */
    private Plan plan(int player, long input, long dropLife) {
        Plan plan = this.publications.newPlan();
        Image<Inventory> inventory = plan.require(this.slots.slot(inventoryKey(player)));
        Inventory has = inventory.value();
        if (has.lastInput >= input) {
            return plan;
        }

        Image<Integer> drop = plan.require(this.slots.slot(DROP_KEY));
        int moved = 0;
        if (drop.isPresent() && drop.life() == dropLife) {
            moved = Math.min(drop.value(), has.room);
            if (moved == drop.value()) {
                plan.retire(drop);
            } else if (moved > 0) {
                plan.update(drop, drop.value() - moved);
            }
        }
        plan.update(inventory, new Inventory(has.items + moved, has.room - moved, input, moved));
        return plan;
    }

    private Inventory inventory(int player) {
        return this.slots.slot(inventoryKey(player)).observe().value();
    }

    @Test
    void loserPlansAgainFromTheRemainder() {
        this.start(1, 64, 5);
        long life = this.slots.slot(DROP_KEY).observe().life();
        Plan first = this.plan(0, 1, life);
        Plan second = this.plan(1, 1, life);

        // The first is decided but still holds its claims when the second comes with the same five items.
        StepPauses.Stop stop = this.pauses.holdAt(0, StepGate.Step.DECIDED);
        CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0), first);
        stop.awaitEntered();
        assertEquals(4, this.slots.slot(DROP_KEY).observe().value());
        assertEquals(PublishResult.RETRY, this.publications.publisher(1).publish(second));
        assertSame(this.slots.slot(DROP_KEY), second.conflict());
        stop.release();
        assertEquals(PublishResult.APPLIED, StepPauses.result(publishing));

        assertEquals(PublishResult.APPLIED, this.publications.publisher(1).publish(this.plan(1, 1, life)));
        assertEquals(new Inventory(1, 0, 1, 1), this.inventory(0));
        assertEquals(new Inventory(4, 60, 1, 4), this.inventory(1));
        assertFalse(this.slots.slot(DROP_KEY).observe().isPresent());

        // The same input again finds its receipt, also when another drop is at the key by then.
        Plan drop = this.publications.newPlan();
        drop.create(drop.require(this.slots.slot(DROP_KEY)), 9);
        assertEquals(PublishResult.APPLIED, this.publications.publisher(0).publish(drop));
        assertEquals(PublishResult.APPLIED, this.publications.publisher(1).publish(this.plan(1, 1, life)));
        assertEquals(new Inventory(4, 60, 1, 4), this.inventory(1));

        // A later input for the old drop takes nothing of the new one.
        assertEquals(PublishResult.APPLIED, this.publications.publisher(1).publish(this.plan(1, 2, life)));
        assertEquals(new Inventory(4, 60, 2, 0), this.inventory(1));
        assertEquals(9, this.slots.slot(DROP_KEY).observe().value());
    }

    @Test
    void racingPickupsConserveTheItemsAtTheNextCut() {
        for (int round = 0; round < 200; round++) {
            PickupTest race = new PickupTest();
            race.start(3, 4, 5);
            long life = race.slots.slot(DROP_KEY).observe().life();
            Threads.runTogether(2, Duration.ofSeconds(10), player -> {
                while (race.publications.publisher(player).publish(race.plan(player, 1, life)) == PublishResult.RETRY) {
                    Thread.onSpinWait();
                }
            });

            SaveCuts.Cut cut = race.publications.saves().begin(0, _ -> {
            });
            assertTrue(cut.isDrained());
            cut.seal();
            assertEquals(5, cut.image(inventoryKey(0)).value().items + cut.image(inventoryKey(1)).value().items);
            assertEquals(2, cut.world().size());
            cut.finish(Set.of());
        }
    }
}
