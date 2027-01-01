package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.turn.TurnPool;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static com.synsenetwork.vanadium.menu.PlainMenu.dirt;
import static com.synsenetwork.vanadium.menu.PlainMenu.pearls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. Its live menus are plain arrays, set by a click that lands or by the test. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PublishedMenusTest {
    private static final int DIMENSION = 0;
    private static final int WORKERS = 2;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final PublishedMenus menus = new PublishedMenus(DIMENSION, this.publications,
            this.publications.publisher(WORKERS), this.pool);

    /** Lets go of the turns that a gate holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    private final HeldStack[] chest = PlainMenu.emptyContainer();

    @AfterEach
    void noTurnFailed() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private final class LiveViewer {
        /** Each at home on another worker, so that one that is held doesn't keep the other waiting for a thief. */
        final UUID id;
        final HeldStack[] own = PlainMenu.emptyPlayer();
        ViewerTurn turn;
        PlainMenu menu;
        boolean outOfReach;

        LiveViewer(int home, HeldStack[]... containers) {
            this.id = new UUID(0, home);
            this.turn = Objects.requireNonNull(menus.join(this.id));
            this.open(containers);
        }

        void open(HeldStack[]... containers) {
            HeldStack[][] parts = new HeldStack[containers.length + 1][];
            System.arraycopy(containers, 0, parts, 0, containers.length);
            parts[containers.length] = this.own;
            this.menu = new PlainMenu(parts);
        }

        boolean click(int slot, MenuClick.Kind kind) {
            MenuClick click = new MenuClick(slot, kind);
            return menus.submit(this.turn, this.menu, this.menu.containers(), click,
                    new PlainClick(this, this.menu, click));
        }

        boolean take(int slot) {
            return this.click(slot, MenuClick.Kind.PRIMARY);
        }

        boolean quickMove(int slot) {
            return this.click(slot, MenuClick.Kind.QUICK_MOVE);
        }

        @Nullable HeldStack carried() {
            return this.menu.get(this.menu.cursor());
        }
    }

    /** Vanilla's handler on plain arrays: with the result if the slots are as it has them, else from what is there. */
    private record PlainClick(LiveViewer viewer, PlainMenu menu, MenuClick click) implements MenuHost {
        @Override
        public boolean isExactly(int slot, @Nullable HeldStack stack) {
            return this.menu.isExactly(slot, stack);
        }

        @Override
        public boolean hasRoomFor(int slot, ItemIdentity item) {
            return this.menu.hasRoomFor(slot, item);
        }

        @Override
        public @Nullable HeldStack hold(int slot) {
            return this.menu.get(slot);
        }

        @Override
        public boolean land(@Nullable ClickResult result) {
            if (this.viewer.outOfReach) {
                return false;
            }
            if (result == null || !result.isCurrent(this)) {
                this.menu.click(this.click);
                return false;
            }
            for (SlotChange change : result.changes()) {
                this.menu.set(change.slot(), change.after());
            }
            return true;
        }
    }

    /** Until turns have decided so many clicks since the start, which the live menus don't know of yet. */
    private void awaitDecided(int clicks) {
        await(() -> this.menus.progress().decided() == clicks, "a click was not decided");
    }

    private void assertEnded(int installed, int handedOver, int dropped) {
        MenuProgress progress = this.menus.progress();
        assertEquals(installed, progress.installed(), "installed");
        assertEquals(handedOver, progress.handedOver(), "handed over");
        assertEquals(dropped, progress.dropped(), "dropped");
        assertEquals(progress.submitted(), progress.finished());
    }

    /** @param parts how many were published since the start */
    private void assertNothingPublished(int parts) {
        for (int i = 1; i <= parts; i++) {
            SlotKey<?> key = new SlotKey<>(DIMENSION, MenuPart.KIND, i);
            assertNull(this.publications.slots().find(key.dimension(), key.kind(), key.high(), key.low()),
                    () -> key + " is left");
        }
    }

    /** Holds every turn of this viewer until {@link #release}. The latch opens with the first. */
    private CountDownLatch hold(LiveViewer viewer) {
        CountDownLatch held = new CountDownLatch(1);
        this.menus.setGate(decided -> {
            if (decided.equals(viewer.id)) {
                held.countDown();
                await(this.release);
            }
        });
        return held;
    }

    @Test
    void aClickLandsOnceAndOnlyWhenTheHostSettles() {
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        assertTrue(viewer.take(0));
        this.awaitDecided(1);
        assertEquals(dirt(9), this.chest[0]);
        assertNull(viewer.carried());

        this.menus.settle();
        this.menus.settle();
        assertNull(this.chest[0]);
        assertEquals(dirt(9), viewer.carried());
        this.assertEnded(1, 0, 0);

        this.menus.closeMenu(viewer.turn);
        this.assertNothingPublished(2);
    }

    /** The second is worked out on top of the first before that is live. */
    @Test
    void clicksFollowEachOtherWithoutWaitingForTheHost() {
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.take(0);
        viewer.click(5, MenuClick.Kind.SECONDARY);
        viewer.take(6);
        this.awaitDecided(3);

        this.menus.settle();
        assertNull(this.chest[0]);
        assertEquals(dirt(1), this.chest[5]);
        assertEquals(dirt(8), this.chest[6]);
        assertNull(viewer.carried());
        this.assertEnded(3, 0, 0);
    }

    /** Both have planned with the whole stack before either publishes, so one has to decide again. */
    @Test
    void oneStackGoesToOneOfTwoViewers() {
        for (int round = 1; round <= 50; round++) {
            CyclicBarrier bothPlanned = new CyclicBarrier(2);
            AtomicInteger planned = new AtomicInteger();
            this.menus.setGate(_ -> {
                if (planned.incrementAndGet() <= 2) {
                    await(bothPlanned);
                }
            });
            this.chest[0] = dirt(64);
            LiveViewer first = new LiveViewer(2 * round, this.chest);
            LiveViewer second = new LiveViewer(2 * round + 1, this.chest);
            first.take(0);
            second.take(0);
            this.awaitDecided(2 * round);
            assertTrue(this.menus.progress().retried() >= round);

            this.menus.settle();
            assertNull(this.chest[0]);
            assertEquals(64, PlainMenu.count(first.own, dirt(1)) + PlainMenu.count(second.own, dirt(1)));
            assertTrue(first.carried() == null || second.carried() == null);
            this.assertEnded(2 * round, 0, 0);
            this.menus.leave(first.turn);
            this.menus.leave(second.turn);
        }
    }

    /** The held one is vanilla's after a while. Its turn goes on afterwards, and finds nothing left to do. */
    @Test
    void aHeldTurnHoldsUpNobodyAndCannotApplyLater() {
        this.chest[0] = dirt(9);
        this.chest[1] = pearls(3);
        LiveViewer slow = new LiveViewer(0, this.chest);
        LiveViewer fast = new LiveViewer(1, this.chest);
        CountDownLatch held = this.hold(slow);
        slow.take(0);
        await(held, "the turn was not held");

        fast.take(1);
        this.awaitDecided(1);
        this.menus.settle();
        assertEquals(pearls(3), fast.carried());
        assertEquals(dirt(9), this.chest[0]);

        for (int i = 1; i < PublishedMenus.MAX_OPEN_TICKS; i++) {
            this.menus.settle();
        }
        assertEquals(dirt(9), slow.carried());
        assertNull(this.chest[0]);
        this.assertEnded(1, 1, 0);

        this.release.countDown();
        await(() -> this.menus.progress().retried() == 1, "the held turn published after its click had ended");
        assertTrue(slow.take(2));
        this.awaitDecided(2);
        this.menus.settle();
        assertEquals(dirt(9), this.chest[2]);
        assertNull(slow.carried());
        this.assertEnded(2, 1, 0);
    }

    /** What the second was decided on top of never was, so both count from what is there. */
    @Test
    void aSlotThatAHopperChangedIsWorkedOutAgain() {
        this.chest[0] = dirt(9);
        LiveViewer first = new LiveViewer(0, this.chest);
        LiveViewer second = new LiveViewer(1, this.chest);
        first.take(0);
        this.awaitDecided(1);
        second.take(0);
        this.awaitDecided(2);
        this.chest[0] = dirt(8);

        this.menus.settle();
        assertNull(this.chest[0]);
        assertEquals(dirt(8), first.carried());
        assertNull(second.carried());
        this.assertEnded(0, 2, 0);
    }

    /** Only what the click is about has to be as it was. */
    @Test
    void anotherSlotMayChangeMeanwhile() {
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.take(0);
        this.awaitDecided(1);
        this.chest[1] = pearls(1);
        this.menus.settle();
        this.assertEnded(1, 0, 0);

        // The published one learns of it before the next click.
        viewer.take(1);
        this.awaitDecided(2);
        this.menus.settle();
        assertEquals(dirt(9), this.chest[1]);
        assertEquals(pearls(1), viewer.carried());
        this.assertEnded(2, 0, 0);
    }

    /** Nothing that the click changes is different, but vanilla would take the slot before. */
    @Test
    void aShiftClickTakesAnEarlierSlotThatAHopperEmptied() {
        this.chest[0] = pearls(3);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.own[0] = dirt(9);
        viewer.quickMove(MenuPart.CONTAINER_SLOTS);
        this.awaitDecided(1);
        this.chest[0] = null;

        this.menus.settle();
        assertEquals(dirt(9), this.chest[0]);
        assertNull(this.chest[1]);
        assertNull(viewer.own[0]);
        this.assertEnded(0, 1, 0);
    }

    @Test
    void aShiftClickFillsAStackThatCameMeanwhile() {
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.own[0] = dirt(9);
        viewer.quickMove(MenuPart.CONTAINER_SLOTS);
        this.awaitDecided(1);
        this.chest[5] = dirt(5);

        this.menus.settle();
        assertNull(this.chest[0]);
        assertEquals(dirt(14), this.chest[5]);
        this.assertEnded(0, 1, 0);
    }

    /** The other way, where the player's inventory changes: as by a pickup, or by something that is used up. */
    @Test
    void aShiftClickFollowsThePlayersInventory() {
        int lastHotbar = MenuPart.INVENTORY_SLOTS - 1;
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.own[lastHotbar] = pearls(3);
        viewer.quickMove(0);
        this.awaitDecided(1);
        viewer.own[lastHotbar] = null;

        this.menus.settle();
        assertNull(this.chest[0]);
        assertEquals(dirt(9), viewer.own[lastHotbar]);
        assertNull(viewer.own[lastHotbar - 1]);
        this.assertEnded(0, 1, 0);
    }

    /** That nothing fits is a result, too, and it holds for as long as nothing does. */
    @Test
    void aShiftClickThatHadNoRoomMovesOnceThereIsSome() {
        Arrays.fill(this.chest, pearls(16));
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.own[0] = dirt(9);
        viewer.quickMove(MenuPart.CONTAINER_SLOTS);
        this.awaitDecided(1);
        this.menus.settle();
        assertEquals(dirt(9), viewer.own[0]);
        this.assertEnded(1, 0, 0);

        viewer.quickMove(MenuPart.CONTAINER_SLOTS);
        this.awaitDecided(2);
        this.chest[7] = null;
        this.menus.settle();
        assertEquals(dirt(9), this.chest[7]);
        assertNull(viewer.own[0]);
        this.assertEnded(1, 1, 0);
    }

    /**
     * The first is handed back, and with it what was decided on top of it. The third clicked before the second did, but
     * its turn had to decide again on top of the second's.
     */
    @Test
    void behindAClickThatIsHandedBackTheOthersKeepTheirOrder() {
        this.chest[0] = dirt(9);
        this.chest[1] = pearls(3);
        LiveViewer first = new LiveViewer(1, this.chest);
        LiveViewer third = new LiveViewer(0, this.chest);
        LiveViewer second = new LiveViewer(3, this.chest);
        CountDownLatch held = this.hold(third);
        first.take(1);
        this.awaitDecided(1);
        third.take(0);
        await(held, "the turn was not held");
        second.take(0);
        this.awaitDecided(2);
        this.release.countDown();
        this.awaitDecided(3);
        this.chest[1] = pearls(2);

        this.menus.settle();
        assertEquals(pearls(2), first.carried());
        assertEquals(dirt(9), second.carried());
        assertNull(third.carried());
        this.assertEnded(0, 3, 0);
    }

    /** Whoever closes the menu first doesn't get what another one's turn has taken already. */
    @Test
    void aClickThatCannotWaitComesAfterThoseBeforeIt() {
        this.chest[0] = dirt(9);
        LiveViewer first = new LiveViewer(0, this.chest);
        LiveViewer second = new LiveViewer(1, this.chest);
        first.take(0);
        this.awaitDecided(1);
        second.take(0);
        this.awaitDecided(2);

        this.menus.closeMenu(second.turn);
        assertEquals(dirt(9), first.carried());
        assertNull(second.carried());
        assertNull(this.chest[0]);
        this.assertEnded(2, 0, 0);
    }

    /** What was decided on top of a click that never happens is worked out again at once. */
    @Test
    void whoLeavesHoldsUpNobody() {
        this.chest[0] = dirt(9);
        LiveViewer gone = new LiveViewer(0, this.chest);
        LiveViewer other = new LiveViewer(1, this.chest);
        gone.take(0);
        this.awaitDecided(1);
        other.take(0);
        this.awaitDecided(2);
        this.menus.leave(gone.turn);

        this.menus.settle();
        assertEquals(dirt(9), other.carried());
        this.assertEnded(0, 1, 1);
    }

    @Test
    void outOfReachNothingMoves() {
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.take(0);
        this.awaitDecided(1);
        viewer.outOfReach = true;
        this.menus.settle();
        assertEquals(dirt(9), this.chest[0]);
        assertNull(viewer.carried());
        this.assertEnded(0, 1, 0);

        // What the turn had published of it is gone.
        viewer.outOfReach = false;
        viewer.take(0);
        this.awaitDecided(2);
        this.menus.settle();
        assertEquals(dirt(9), viewer.carried());
        this.assertEnded(1, 1, 0);
    }

    /** As before the menu closes, or the player drops something. */
    @Test
    void aClickThatCannotWaitLandsWithoutItsTurn() {
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        CountDownLatch held = this.hold(viewer);
        viewer.take(0);
        await(held, "the turn was not held");
        this.menus.closeMenu(viewer.turn);
        assertEquals(dirt(9), viewer.carried());
        assertNull(this.chest[0]);

        this.release.countDown();
        await(() -> this.menus.progress().retried() == 1, "the turn published after its click had ended");
        this.menus.settle();
        assertEquals(dirt(9), viewer.carried());
        this.assertEnded(0, 1, 0);
        this.assertNothingPublished(2);
    }

    @Test
    void openClicksAreInOneMenu() {
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        viewer.take(0);
        this.awaitDecided(1);
        viewer.open(this.chest);
        assertFalse(viewer.take(1));
        this.menus.settleAll(viewer.turn);
        assertTrue(viewer.take(1));
        this.awaitDecided(2);
        this.menus.settle();
        assertEquals(dirt(9), this.chest[1]);
        this.assertEnded(2, 0, 0);
    }

    @Test
    void aStuckTurnTakesNoMoreThanItsShare() {
        LiveViewer viewer = new LiveViewer(0, this.chest);
        CountDownLatch held = this.hold(viewer);
        for (int i = 0; i < ViewerTurn.MAX_OPEN; i++) {
            assertTrue(viewer.take(i));
        }
        await(held, "the turn was not held");
        assertFalse(viewer.take(0));

        // They have ended, but the turn still has them.
        this.menus.settleAll(viewer.turn);
        assertFalse(viewer.take(0));
        this.assertEnded(0, ViewerTurn.MAX_OPEN, 0);
    }

    @Test
    void whoLeavesTakesNothing() {
        this.chest[0] = dirt(9);
        LiveViewer gone = new LiveViewer(0, this.chest);
        gone.take(0);
        this.awaitDecided(1);
        this.menus.leave(gone.turn);
        this.menus.settle();
        assertEquals(dirt(9), this.chest[0]);
        assertNull(gone.carried());
        this.assertEnded(0, 0, 1);

        LiveViewer back = new LiveViewer(0, this.chest);
        back.take(0);
        this.awaitDecided(2);
        this.menus.settle();
        assertEquals(dirt(9), back.carried());
        this.assertEnded(1, 0, 1);
    }

    @Test
    void closingCarriesOutWhatIsOpen() {
        this.chest[0] = dirt(9);
        LiveViewer viewer = new LiveViewer(0, this.chest);
        CountDownLatch held = this.hold(viewer);
        viewer.take(0);
        await(held, "the turn was not held");
        this.menus.close();
        this.menus.close();
        assertEquals(dirt(9), viewer.carried());
        assertFalse(viewer.take(1));
        this.assertEnded(0, 1, 0);
    }

    /** One player has both halves of a double chest in the menu and the other, for whatever reason, only the second. */
    @Test
    void menusShareTheHalfThatBothShow() {
        HeldStack[] other = PlainMenu.emptyContainer();
        other[0] = dirt(9);
        LiveViewer both = new LiveViewer(0, this.chest, other);
        LiveViewer half = new LiveViewer(1, other);
        both.take(MenuPart.CONTAINER_SLOTS);
        this.awaitDecided(1);
        half.take(0);
        this.awaitDecided(2);

        this.menus.settle();
        assertEquals(dirt(9), both.carried());
        assertNull(half.carried());
        assertNull(other[0]);
        this.assertEnded(2, 0, 0);
    }

    @Test
    void aHeldTurnInOneHalfLeavesTheOtherAlone() {
        HeldStack[] other = PlainMenu.emptyContainer();
        other[0] = dirt(9);
        LiveViewer slow = new LiveViewer(0, this.chest);
        LiveViewer both = new LiveViewer(1, this.chest, other);
        CountDownLatch held = this.hold(slow);
        slow.take(0);
        await(held, "the turn was not held");
        both.take(MenuPart.CONTAINER_SLOTS);
        this.awaitDecided(1);
        this.menus.settle();
        assertEquals(dirt(9), both.carried());
    }

    /** Three players in two chests, one of them in both at once, with a hopper between any two clicks. */
    @Test
    void randomClicksNeitherMakeNorLoseItems() {
        for (int seed = 0; seed < 20; seed++) {
            Random random = new Random(seed);
            HeldStack[] left = PlainMenu.emptyContainer();
            HeldStack[] right = PlainMenu.emptyContainer();
            for (int i = 0; i < MenuPart.CONTAINER_SLOTS; i += 2) {
                left[i] = dirt(1 + random.nextInt(64));
                right[i] = pearls(1 + random.nextInt(16));
            }
            List<LiveViewer> viewers = List.of(new LiveViewer(3 * seed, left), new LiveViewer(3 * seed + 1, right),
                    new LiveViewer(3 * seed + 2, left, right));
            int dirt = countAll(dirt(1), viewers, left, right);
            int pearls = countAll(pearls(1), viewers, left, right);

            for (int step = 0; step < 500; step++) {
                LiveViewer viewer = viewers.get(random.nextInt(viewers.size()));
                switch (random.nextInt(10)) {
                    case 0 -> this.menus.settle();
                    case 1 -> swapTwo(random.nextBoolean() ? left : right, random);
                    case 2 -> viewer.outOfReach = !viewer.outOfReach;
                    case 3 -> {
                        if (random.nextInt(5) == 0) {
                            this.menus.closeMenu(viewer.turn);
                        }
                    }
                    default -> this.clickAnywhere(viewer, random);
                }
                assertEquals(dirt, countAll(dirt(1), viewers, left, right), "dirt with seed " + seed);
                assertEquals(pearls, countAll(pearls(1), viewers, left, right), "pearls with seed " + seed);
            }

            viewers.forEach(viewer -> this.menus.leave(viewer.turn));
            MenuProgress progress = this.menus.progress();
            assertEquals(progress.submitted(), progress.finished());
        }
    }

    /** As the packet handler does it: what gets no turn is vanilla's, behind the open ones. */
    private void clickAnywhere(LiveViewer viewer, Random random) {
        int slot = random.nextInt(viewer.menu.cursor());
        MenuClick.Kind kind = MenuClick.Kind.values()[random.nextInt(MenuClick.Kind.values().length)];
        if (!viewer.click(slot, kind)) {
            this.menus.settleAll(viewer.turn);
            viewer.menu.click(new MenuClick(slot, kind));
        }
    }

    private static void swapTwo(HeldStack[] container, Random random) {
        int from = random.nextInt(container.length);
        int to = random.nextInt(container.length);
        HeldStack moved = container[from];
        container[from] = container[to];
        container[to] = moved;
    }

    private static int countAll(HeldStack like, List<LiveViewer> viewers, HeldStack[]... containers) {
        int count = 0;
        for (HeldStack[] container : containers) {
            count += PlainMenu.count(container, like);
        }
        for (LiveViewer viewer : viewers) {
            count += PlainMenu.count(viewer.own, like);
        }
        return count;
    }
}
