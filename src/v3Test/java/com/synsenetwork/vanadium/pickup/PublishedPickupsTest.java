package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.inventory.DropTouch;
import com.synsenetwork.vanadium.inventory.DroppedStack;
import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.inventory.PlayerInventory;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.SaveCuts;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. Its live players and drops are plain fields, set by a projection or the test. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PublishedPickupsTest {
    private static final int DIMENSION = 0;
    private static final int WORKERS = 2;
    private static final int PLAYER_SLOTS = 43;
    private static final AABB AT_PLAYER = new AABB(0, 0, 0, 1, 2, 1);
    private static final AABB AT_FEET = new AABB(0, 0, 0, 0.25, 0.25, 0.25);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        bind(Items.DIRT);
        bind(Items.COBBLESTONE);
    }

    private final ItemIdentities identities = new ItemIdentities();
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final PublishedPickups published = new PublishedPickups(DIMENSION, this.publications,
            this.publications.publisher(WORKERS), this.pool);

    /** Lets the workers go that {@link #holdWorkers} keeps. */
    private final CountDownLatch release = new CountDownLatch(1);

    /** How many touches the test has made. */
    private int submitted;

    @SuppressWarnings("deprecation")
    private static void bind(Item item) {
        item.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
    }

    @AfterEach
    void noTurnFailed() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private final class LiveDrop {
        final UUID id = UUID.randomUUID();
        /** Null once it is gone. */
        @Nullable HeldStack stack;

        LiveDrop(int count) {
            this.stack = dirt(count);
        }

        int count() {
            return this.stack == null ? 0 : this.stack.count();
        }
    }

    private final class LivePlayer {
        final UUID id = UUID.randomUUID();
        PlayerInventory inventory;
        final PlayerPickups pickups;

        LivePlayer(HeldSlots slots) {
            this.inventory = new PlayerInventory(slots, 0);
            this.pickups = join(this);
        }

        void touch(LiveDrop live) {
            if (this.pickups.open.isEmpty()) {
                published.replaceInventory(this.pickups, this.inventory);
            }
            PublishedDrop drop = published.drop(live.id);
            if (drop == null) {
                drop = published.offer(live.id, new DroppedStack(live.stack, 0, null), new DropBody(AT_FEET));
            }
            published.submit(this.pickups, drop, 0, transfer -> this.project(live, transfer));
            submitted++;
        }

        private boolean project(LiveDrop live, PickupTransfer transfer) {
            if (this.inventory != transfer.before() || !Objects.equals(live.stack, transfer.drop().stack())) {
                return false;
            }
            int left = live.count() - transfer.receipt().moved().count();
            live.stack = left == 0 ? null : live.stack.withCount(left);
            this.inventory = transfer.after();
            return true;
        }

        int dirt() {
            int count = 0;
            for (int i = 0; i < PLAYER_SLOTS; i++) {
                HeldStack stack = this.inventory.slots().get(i);
                if (stack != null && stack.item().item() == Items.DIRT) {
                    count += stack.count();
                }
            }
            return count;
        }
    }

    private @Nullable PlayerPickups join(LivePlayer player) {
        return this.published.join(player.id, new PickerBody(DropTouch.reachOf(AT_PLAYER), true, false),
                player.inventory);
    }

    private HeldStack dirt(int count) {
        return this.identities.hold(new ItemStack(Items.DIRT, count));
    }

    /** Room for so much dirt and nothing else. */
    private HeldSlots roomFor(int count) {
        HeldSlots slots = HeldSlots.empty(PLAYER_SLOTS);
        HeldStack cobblestone = this.identities.hold(new ItemStack(Items.COBBLESTONE, 64));
        for (int i = 1; i < PLAYER_SLOTS; i++) {
            slots = slots.with(i, cobblestone);
        }
        return slots.with(0, this.dirt(64 - count));
    }

    /** No other turn begins before {@link #release}. */
    private void holdWorkers() {
        CountDownLatch held = new CountDownLatch(WORKERS);
        for (int i = 0; i < WORKERS; i++) {
            TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, i, (_, _) -> {
                held.countDown();
                await(this.release);
            });
            assertNotNull(handle);
            handle.signal();
        }
        await(held, "the workers were not held");
    }

    /** Until all touches are settled by turns, which the live ones don't know of yet. */
    private void awaitTurns() {
        await(() -> this.published.progress().settled() == this.submitted, "a pickup was not settled");
    }

    private void assertProgress(long projected, long discarded) {
        PickupProgress progress = this.published.progress();
        assertEquals(projected, progress.projected());
        assertEquals(discarded, progress.discarded());
    }

    @Test
    void theTentativeInventoryAndDropNeverReachASave() {
        LivePlayer player = new LivePlayer(HeldSlots.empty(PLAYER_SLOTS));
        player.touch(new LiveDrop(5));
        this.awaitTurns();

        CountDownLatch drained = new CountDownLatch(1);
        SaveCuts.Cut cut = this.publications.saves().begin(0, _ -> drained.countDown());
        await(drained, "a pickup kept the save waiting");
        cut.seal();
        assertTrue(cut.changes().isEmpty(), "a tentative pickup retained dirty images");
        cut.finish(Set.of());
        this.published.settle();
        assertEquals(5, player.dirt());
    }

    @Test
    void liveStateChangesOnceAndOnlyWhenTheHostSettles() {
        LivePlayer player = new LivePlayer(HeldSlots.empty(PLAYER_SLOTS));
        LiveDrop first = new LiveDrop(5);
        LiveDrop second = new LiveDrop(7);
        player.touch(first);
        assertTrue(player.pickups.mustWaitFor(first.id));
        player.touch(second);
        this.awaitTurns();
        assertEquals(5, first.count());
        assertEquals(0, player.dirt());

        this.published.settle();
        this.published.settle();
        assertEquals(0, first.count() + second.count());
        assertEquals(12, player.dirt());
        this.assertProgress(2, 0);
        assertNull(this.published.drop(first.id));
        assertFalse(player.pickups.mustWaitFor(first.id));
    }

    @Test
    void partOfADropLeavesTheRest() {
        LivePlayer player = new LivePlayer(this.roomFor(1));
        LiveDrop drop = new LiveDrop(5);
        player.touch(drop);
        this.awaitTurns();
        this.published.settle();
        assertEquals(4, drop.count());
        assertEquals(64, player.dirt());
    }

    /** One has room for three of five and the other for the rest, whoever comes first. */
    @Test
    void twoPlayersShareADrop() {
        for (int round = 1; round <= 200; round++) {
            LivePlayer first = new LivePlayer(this.roomFor(3));
            LivePlayer second = new LivePlayer(this.roomFor(3));
            LiveDrop drop = new LiveDrop(5);
            first.touch(drop);
            second.touch(drop);

            // Also between the two, when one can have come back without the other that it follows.
            await(() -> {
                this.published.settle();
                return first.pickups.open.isEmpty() && second.pickups.open.isEmpty();
            }, "a pickup was not finished");
            assertEquals(0, drop.count());
            assertEquals(61 + 61 + 5, first.dirt() + second.dirt());
            this.assertProgress(2L * round, 0);
            this.published.leave(first.pickups);
            this.published.leave(second.pickups);
        }
    }

    /** The host looks at the one first whose turn came second. */
    @Test
    void laterTransferWaitsForTheEarlierOne() {
        LivePlayer early = new LivePlayer(this.roomFor(3));
        LivePlayer late = new LivePlayer(this.roomFor(4));
        LiveDrop other = new LiveDrop(1);
        LiveDrop shared = new LiveDrop(5);
        late.touch(other);
        early.touch(shared);
        this.awaitTurns();
        late.touch(shared);
        this.awaitTurns();

        this.published.settle();
        this.assertProgress(3, 0);
        assertEquals(64, early.dirt());
        assertEquals(63, late.dirt());
        assertEquals(0, shared.count());
    }

    @Test
    void changedInventoryIsNotOverwritten() {
        LivePlayer player = new LivePlayer(HeldSlots.empty(PLAYER_SLOTS));
        LiveDrop first = new LiveDrop(5);
        LiveDrop second = new LiveDrop(7);
        this.holdWorkers();
        player.touch(first);
        player.touch(second);
        PlayerInventory changed = new PlayerInventory(this.roomFor(20), 0);
        player.inventory = changed;
        this.release.countDown();
        this.awaitTurns();
        this.published.settle();
        assertEquals(changed, player.inventory);
        assertEquals(5, first.count());
        assertEquals(7, second.count());
        this.assertProgress(0, 2);

        // The next touch begins with what the player has then.
        player.touch(first);
        this.awaitTurns();
        this.published.settle();
        assertEquals(0, first.count());
        assertEquals(44 + 5, player.dirt());
    }

    @Test
    void discardedTransferTakesThoseAfterItAlong() {
        LivePlayer first = new LivePlayer(this.roomFor(3));
        LivePlayer second = new LivePlayer(this.roomFor(3));
        LiveDrop drop = new LiveDrop(5);
        first.touch(drop);
        this.awaitTurns();
        second.touch(drop);
        this.awaitTurns();
        first.inventory = new PlayerInventory(this.roomFor(0), 0);

        this.published.settle();
        this.assertProgress(0, 2);
        assertEquals(5, drop.count());
        assertEquals(61, second.dirt());

        second.touch(drop);
        this.awaitTurns();
        this.published.settle();
        assertEquals(2, drop.count());
        assertEquals(64, second.dirt());
    }

    /** It despawned, or was merged into another. */
    @Test
    void changedDropIsNotTaken() {
        LivePlayer player = new LivePlayer(HeldSlots.empty(PLAYER_SLOTS));
        LiveDrop despawned = new LiveDrop(5);
        player.touch(despawned);
        this.awaitTurns();
        despawned.stack = null;
        this.published.settle();

        LiveDrop merged = new LiveDrop(5);
        player.touch(merged);
        this.awaitTurns();
        merged.stack = this.dirt(9);
        this.published.settle();
        assertEquals(0, player.dirt());
        assertEquals(9, merged.count());
        this.assertProgress(0, 2);
    }

    @Test
    void playerWhoLeftGetsNothing() {
        LivePlayer settled = new LivePlayer(HeldSlots.empty(PLAYER_SLOTS));
        LiveDrop first = new LiveDrop(5);
        settled.touch(first);
        this.awaitTurns();
        this.published.leave(settled.pickups);

        LivePlayer waiting = new LivePlayer(HeldSlots.empty(PLAYER_SLOTS));
        LiveDrop second = new LiveDrop(5);
        this.holdWorkers();
        waiting.touch(second);
        this.published.leave(waiting.pickups);
        assertNull(this.join(waiting), "the earlier life has an open pickup");
        this.release.countDown();
        this.awaitTurns();
        this.published.settle();

        assertEquals(0, settled.dirt() + waiting.dirt());
        assertEquals(5, first.count());
        assertEquals(5, second.count());
        // The second was never published, so there is nothing to discard.
        this.assertProgress(0, 1);
        assertNotNull(this.join(waiting));
    }

    @Test
    void closingLeavesOpenPickupsOnTheGround() {
        LivePlayer player = new LivePlayer(HeldSlots.empty(PLAYER_SLOTS));
        LiveDrop drop = new LiveDrop(5);
        this.holdWorkers();
        player.touch(drop);
        this.published.close();
        this.published.close();
        this.release.countDown();
        this.pool.close();

        this.published.settle();
        assertEquals(5, drop.count());
        assertEquals(0, player.dirt());
        assertEquals(new PickupProgress(1, 0, 0, 0, 0), this.published.progress());
    }
}
