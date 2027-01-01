package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.SaveCuts;
import com.synsenetwork.vanadium.turn.TurnPool;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. Its live items are plain fields, which a merge or the test changes. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PublishedMergesTest {
    private static final int DIMENSION = 0;
    private static final int WORKERS = 2;
    private static final double SIZE = 0.25;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        MergeCellsTest.bind(Items.DIRT);
        MergeCellsTest.bind(Items.COBBLESTONE);
    }

    /** As in vanilla, somebody can change the count or put another one in its place. */
    private static final class LiveStack {
        private final Item item;
        private int count;

        private LiveStack(Item item, int count) {
            this.item = item;
            this.count = count;
        }
    }

    private static final class LiveItem {
        private final UUID id = UUID.randomUUID();
        private LiveStack stack;
        private double x;
        private double z;
        private @Nullable UUID owner;
        private boolean gone;

        private LiveItem(Item item, int count, double x, double z) {
            this.stack = new LiveStack(item, count);
            this.x = x;
            this.z = z;
        }

        private AABB box() {
            return new AABB(this.x - SIZE / 2, 0, this.z - SIZE / 2, this.x + SIZE / 2, SIZE, this.z + SIZE / 2);
        }
    }

    private final class PlainHost implements MergeHost<LiveItem> {
        @Override
        public @Nullable MergeItem capture(LiveItem entity) {
            if (entity.gone || entity.stack.count == 0 || entity.stack.count >= MergeItem.MAX_COUNT) {
                return null;
            }
            HeldStack held = identities.hold(new ItemStack(entity.stack.item, entity.stack.count));
            return new MergeItem(entity.id, held, entity.owner, entity.box(), false);
        }

        @Override
        public Object stackOf(LiveItem entity) {
            return entity.stack;
        }

        @Override
        public boolean isNear(LiveItem entity, MergeItem captured) {
            return captured.equals(this.capture(entity));
        }

        @Override
        public boolean isExactly(LiveItem entity, MergeItem captured) {
            return !entity.gone && entity.stack.count == captured.stack().count()
                    && entity.stack.item == captured.stack().item().item()
                    && Objects.equals(entity.owner, captured.owner());
        }

        @Override
        public boolean reaches(LiveItem asker, LiveItem other) {
            return MergeItem.reaches(asker.box(), other.box());
        }

        @Override
        public void merge(LiveItem survivor, LiveItem absorbed) {
            assertFalse(survivor.gone || absorbed.gone, "a merge has an item that is gone");
            int count = survivor.stack.count + absorbed.stack.count;
            assertTrue(count <= MergeItem.MAX_COUNT, "more than fits");
            survivor.stack = new LiveStack(survivor.stack.item, count);
            absorbed.stack.count = 0;
            discard(absorbed);
            afterMerge.run();
        }
    }

    private final ItemIdentities identities = new ItemIdentities();
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 64, 64);
    private final TurnPool pool = new TurnPool(WORKERS, 256, 1, (_, thrown) -> this.failure.set(thrown));
    private final PublishedMerges<LiveItem> merges = new PublishedMerges<>(DIMENSION, this.publications,
            this.publications.publisher(WORKERS), this.pool, new PlainHost());
    private final List<LiveItem> items = new ArrayList<>();

    /** As what hears of an entity that goes. */
    private Runnable afterMerge = () -> {
    };

    /** Lets go of the turns that a gate holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void noTurnFailed() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private LiveItem add(Item item, int count, double x, double z) {
        LiveItem live = new LiveItem(item, count, x, z);
        this.items.add(live);
        return live;
    }

    private LiveItem dirt(int count, double x) {
        return this.add(Items.DIRT, count, x, 0);
    }

    /** As the level's callback for an entity that goes. */
    private void discard(LiveItem item) {
        item.gone = true;
        this.merges.remove(item);
    }

    private int total() {
        int total = 0;
        for (LiveItem item : this.items) {
            total += item.gone ? 0 : item.stack.count;
        }
        return total;
    }

    private long left() {
        return this.items.stream().filter(item -> !item.gone).count();
    }

    /** One after the other, so that the later one finds the earlier one and nobody else searches. */
    private void askInTurn(LiveItem... asking) {
        for (LiveItem item : asking) {
            this.merges.ask(item);
            this.awaitAnswers();
        }
    }

    /** Until the turns have answered everything. The host hasn't looked at it yet. */
    private void awaitAnswers() {
        await(() -> this.merges.progress().answered() == this.merges.progress().submitted(),
                "a search was not answered");
    }

    /** Ticks until no search is left. */
    private void settleAll() {
        await(() -> {
            this.merges.settle();
            return this.merges.isIdle();
        }, "the searches don't end");
    }

    private void askAll() {
        for (LiveItem item : this.items) {
            if (!item.gone) {
                this.merges.ask(item);
            }
        }
        this.settleAll();
    }

    private void assertNothingLeftToMerge() {
        PlainHost host = new PlainHost();
        for (LiveItem item : this.items) {
            for (LiveItem other : this.items) {
                MergeItem first = host.capture(item);
                MergeItem second = host.capture(other);
                assertFalse(item != other && first != null && second != null && first.takes(second)
                        && host.reaches(item, other), "two items that fit are still apart");
            }
        }
    }

    @Test
    void theLargerStackStaysAndTheAskerGoesIntoAnEqualOne() {
        LiveItem large = this.dirt(20, 0);
        LiveItem small = this.dirt(5, 0.5);
        this.askInTurn(large, small);
        this.settleAll();
        assertTrue(small.gone);
        assertEquals(25, large.stack.count);

        LiveItem first = this.dirt(7, 10);
        LiveItem second = this.dirt(7, 10.5);
        this.askInTurn(first, second);
        this.settleAll();
        assertTrue(second.gone);
        assertEquals(14, first.stack.count);
    }

    @Test
    void nothingHappensBeforeTheHostSettles() {
        LiveItem first = this.dirt(1, 0);
        LiveItem second = this.dirt(2, 0);
        this.askInTurn(first, second);
        assertEquals(1, this.merges.progress().decided());
        assertEquals(1, first.stack.count);
        assertEquals(2, second.stack.count);
        this.merges.settle();
        assertEquals(1, this.left());
        assertEquals(3, this.total());
    }

    /** Each pair has one of the two on either side of a border of cells, or of 0. */
    @Test
    void pairsMergeAcrossCellsOnBothSidesOfZero() {
        double[] borders = {0, -2, 2, -16, 16, -512, 29_999_984, -29_999_984};
        for (double border : borders) {
            this.add(Items.DIRT, 3, border - 0.3, border - 0.3);
            this.add(Items.DIRT, 4, border + 0.3, border + 0.3);
        }
        this.askAll();
        assertEquals(borders.length, this.left());
        assertEquals(borders.length * 7, this.total());
    }

    @Test
    void whatIsNoStackStaysApart() {
        this.dirt(1, 0);
        this.add(Items.COBBLESTONE, 1, 0, 0);
        this.dirt(1, 0).owner = new UUID(0, 1);
        this.dirt(1, 0).owner = new UUID(0, 2);
        this.dirt(64, 0);
        // Too far for the first one.
        this.dirt(1, 0.8);
        this.askAll();
        assertEquals(6, this.left());
        assertEquals(0, this.merges.progress().decided());
    }

    /** More than one merge takes and more than one tick's searches, with others between them. */
    @Test
    void aDensePileBecomesAsFewStacksAsFit() {
        Random random = new Random(3);
        for (int i = 0; i < 1000; i++) {
            this.add(i % 4 == 0 ? Items.COBBLESTONE : Items.DIRT, 1 + random.nextInt(5),
                    random.nextDouble(-0.2, 0.2), random.nextDouble(-0.2, 0.2));
        }
        int total = this.total();
        this.askAll();
        assertEquals(total, this.total());
        this.assertNothingLeftToMerge();
        assertEquals(1000 - this.left(), this.merges.progress().absorbed());
    }

    /** More than a turn looks at. None fits but one, wherever it is. */
    @Test
    void aSearchThatTakesSeveralTurnsFindsTheOnlyOne() {
        List<LiveItem> full = new ArrayList<>();
        for (int i = 0; i < 2 * MergeTurn.MAX_EXAMINED; i++) {
            full.add(this.dirt(60, 0));
        }
        LiveItem fitting = this.dirt(50, 0);
        LiveItem asker = this.dirt(10, 0);
        for (LiveItem item : full) {
            this.merges.ask(item);
        }
        this.merges.ask(fitting);
        this.settleAll();
        assertEquals(0, this.merges.progress().decided());

        this.merges.ask(asker);
        this.settleAll();
        assertTrue(asker.gone);
        assertEquals(60, fitting.stack.count);
    }

    /** Each time the turn has decided, and the live item is another one before the host gets to it. */
    @Test
    void aStaleMemberRefusesTheWholeMerge() {
        List<Runnable> changes = new ArrayList<>();
        LiveItem[] pair = new LiveItem[2];
        changes.add(() -> pair[0].stack.count -= 2);
        changes.add(() -> pair[0].stack = new LiveStack(Items.DIRT, pair[0].stack.count));
        changes.add(() -> pair[0].stack = new LiveStack(Items.COBBLESTONE, pair[0].stack.count));
        changes.add(() -> pair[0].owner = new UUID(0, 1));
        changes.add(() -> pair[0].x += 5);
        changes.add(() -> this.discard(pair[0]));
        changes.add(() -> this.discard(pair[1]));
        for (Runnable change : changes) {
            MergeProgress before = this.merges.progress();
            this.items.clear();
            pair[0] = this.dirt(20, 0);
            pair[1] = this.dirt(10, 0.5);
            this.askInTurn(pair);
            assertEquals(before.decided() + 1, this.merges.progress().decided());

            change.run();
            int total = this.total();
            long left = this.left();
            this.merges.settle();
            assertEquals(before.refused() + 1, this.merges.progress().refused());
            assertEquals(before.landed(), this.merges.progress().landed());
            assertEquals(total, this.total());
            assertEquals(left, this.left());

            // Those that still can merge do so after all.
            this.settleAll();
            assertEquals(total, this.total());
            this.assertNothingLeftToMerge();
            this.items.stream().filter(item -> !item.gone).forEach(this::discard);
        }
    }

    /** Both have planned with the item between them before either reserves it, so one has to look again. */
    @Test
    void oneOfTwoSimultaneousSearchesGetsTheItemBetweenThem() {
        for (int round = 1; round <= 50; round++) {
            this.items.clear();
            LiveItem left = this.dirt(5, -0.7);
            LiveItem middle = this.dirt(10, 0);
            LiveItem right = this.dirt(5, 0.7);
            this.askInTurn(middle);
            this.settleAll();

            CyclicBarrier bothPlanned = new CyclicBarrier(2);
            AtomicInteger planned = new AtomicInteger();
            this.merges.setGate((_, _) -> {
                if (planned.incrementAndGet() <= 2) {
                    await(bothPlanned);
                }
            });
            this.merges.ask(left);
            this.merges.ask(right);
            this.awaitAnswers();
            assertEquals(2 * round - 1, this.merges.progress().decided());
            assertTrue(this.merges.progress().retried() >= round);

            // The middle one asks again, and finds the other.
            this.settleAll();
            assertEquals(1, this.left());
            assertEquals(20, middle.stack.count);
            this.discard(middle);
            this.merges.setGate(MergeGate.OPEN);
        }
    }

    /** The search reads the cell that the item leaves before the move, and the one that it enters after it. */
    @Test
    void anItemThatMovesDuringTheSearchIsTakenOnce() {
        LiveItem large = this.dirt(20, 0.6);
        LiveItem moving = this.dirt(6, -0.3);
        LiveItem asker = this.dirt(5, 0.2);
        this.askInTurn(large, moving);
        this.settleAll();
        assertEquals(0, this.merges.progress().decided());

        CountDownLatch sampled = new CountDownLatch(1);
        this.merges.setGate(new MergeGate() {
            @Override
            public void sampled(UUID id) {
                // Cells are read from the lowest x up, and only the moving one is below 0.
                if (id.equals(asker.id) && sampled.getCount() == 1) {
                    sampled.countDown();
                    await(release);
                }
            }

            @Override
            public void decided(UUID id, UUID survivor) {
            }
        });
        this.merges.ask(asker);
        await(sampled, "the search has read no cell");
        moving.x = 0.3;
        this.merges.track(moving);
        this.release.countDown();
        this.awaitAnswers();
        assertEquals(1, this.merges.progress().decided());
        assertEquals(0, this.merges.progress().retried());

        this.merges.settle();
        assertEquals(1, this.merges.progress().landed());
        assertEquals(2, this.merges.progress().absorbed());
        assertTrue(moving.gone && asker.gone);
        assertEquals(31, large.stack.count);
        this.settleAll();
        assertEquals(31, this.total());
    }

    @Test
    void whatIsAnsweredWhileMergesLandWaitsForTheNextTick() {
        LiveItem waiting = this.dirt(20, 10);
        LiveItem late = this.dirt(5, 10.5);
        this.askInTurn(waiting);
        this.settleAll();
        this.askInTurn(this.dirt(20, 0), this.dirt(5, 0.5));

        this.afterMerge = () -> {
            this.afterMerge = () -> {
            };
            this.merges.ask(late);
            this.awaitAnswers();
        };
        this.merges.settle();
        assertEquals(2, this.merges.progress().decided());
        assertEquals(1, this.merges.progress().landed());
        assertFalse(late.gone);

        this.settleAll();
        assertEquals(2, this.merges.progress().landed());
        assertEquals(25, waiting.stack.count);
    }

    @Test
    void aHeldTurnHoldsUpNobodyAndCannotMergeLater() {
        LiveItem wanted = this.dirt(20, 0);
        LiveItem slow = this.dirt(5, -0.6);
        LiveItem fast = this.dirt(6, 0.6);
        LiveItem other = this.dirt(7, 3);
        LiveItem another = this.dirt(8, 3);
        this.askInTurn(wanted, other);
        this.settleAll();

        CountDownLatch held = new CountDownLatch(1);
        this.merges.setGate((asker, _) -> {
            if (asker.equals(slow.id) && held.getCount() == 1) {
                held.countDown();
                await(this.release);
            }
        });
        this.merges.ask(slow);
        await(held, "the search was not held");

        this.merges.ask(another);
        this.merges.ask(fast);
        await(() -> {
            this.merges.settle();
            // The wanted one looks for more by itself, and so finds the one whose search is held.
            return other.gone && fast.gone && slow.gone;
        }, "a held turn holds up others");
        assertEquals(15, another.stack.count);
        assertEquals(31, wanted.stack.count);

        // What it has decided on is no longer so.
        this.release.countDown();
        this.settleAll();
        assertTrue(this.merges.progress().retried() >= 1);
        assertEquals(31, wanted.stack.count);
        assertEquals(46, this.total());
    }

    /** Others add, take and move items all the time, in the middle of searches and before their results land. */
    @Test
    void nothingIsLostOrDoubledWhileOthersTakeItems() {
        Random random = new Random(11);
        int expected = 0;
        for (int tick = 0; tick < 2000; tick++) {
            for (int i = 0; i < 4; i++) {
                int count = 1 + random.nextInt(20);
                this.add(Items.DIRT, count, random.nextDouble(-2, 2), random.nextDouble(-2, 2));
                expected += count;
            }
            if (tick % 4 == 0) {
                // Then what was decided is certainly still open while the items change.
                this.awaitAnswers();
            }
            for (LiveItem item : List.copyOf(this.items)) {
                int what = item.gone ? -1 : random.nextInt(40);
                if (what == 0) {
                    expected -= item.stack.count;
                    this.discard(item);
                } else if (what == 1 && item.stack.count > 1) {
                    item.stack.count--;
                    expected--;
                } else if (what == 2) {
                    item.x = -item.x;
                } else if (what < 10 && what > 0) {
                    this.merges.ask(item);
                }
                this.merges.track(item);
            }

            this.merges.settle();
            this.items.removeIf(item -> item.gone);
            assertEquals(expected, this.total());
        }
        assertTrue(this.merges.progress().landed() > 0);
        assertTrue(this.merges.progress().refused() > 0);

        this.askAll();
        assertEquals(expected, this.total());
        this.assertNothingLeftToMerge();
    }

    /** The live items are saved, and nobody knows yet whether this happens. */
    @Test
    void anOpenMergeReachesNoSave() {
        this.askInTurn(this.dirt(1, 0), this.dirt(2, 0));
        CountDownLatch drained = new CountDownLatch(1);
        SaveCuts.Cut cut = this.publications.saves().begin(0, _ -> drained.countDown());
        await(drained, "a merge kept the save waiting");
        cut.seal();
        assertTrue(cut.changes().isEmpty());
        cut.finish(Set.of());
    }

    @Test
    void closingLeavesTheLiveItemsAsTheyAre() {
        LiveItem first = this.dirt(1, 0);
        LiveItem second = this.dirt(2, 0);
        this.askInTurn(first, second);
        this.merges.close();
        this.merges.close();
        this.merges.settle();
        this.merges.ask(first);
        this.discard(second);
        assertEquals(0, this.merges.progress().landed());
        assertEquals(1, first.stack.count);
        assertEquals(2, second.stack.count);
    }

    /** All workers are held, so the other searches have turns that haven't begun. */
    @Test
    void closingEndsTheSearchesThatWaitForAWorker() {
        LiveItem first = this.dirt(20, 0);
        LiveItem second = this.dirt(20, 10);
        this.askInTurn(first, second);
        this.settleAll();

        CountDownLatch held = new CountDownLatch(WORKERS);
        this.merges.setGate((_, _) -> {
            held.countDown();
            await(this.release);
        });
        this.merges.ask(this.dirt(5, 0.5));
        this.merges.ask(this.dirt(5, 10.5));
        await(held, "the searches were not held");
        this.merges.ask(this.dirt(5, 20));
        this.merges.ask(this.dirt(5, 30));
        assertEquals(6, this.merges.progress().submitted());

        this.merges.close();
        assertTrue(this.merges.isIdle());
        this.release.countDown();
        await(() -> this.pool.ownerCount() == 0, "a search keeps its place in the pool");
        assertEquals(4, this.merges.progress().answered());
        this.merges.settle();
        assertEquals(0, this.merges.progress().landed());
        assertEquals(60, this.total());
        assertEquals(6, this.left());
    }
}
