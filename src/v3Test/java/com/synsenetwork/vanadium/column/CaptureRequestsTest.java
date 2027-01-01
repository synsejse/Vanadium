package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
final class CaptureRequestsTest {
    private static final long LIMIT_SECONDS = 30;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(2, 64, 1, (handle, thrown) -> this.failure.set(thrown));
    private final List<Long> captured = new ArrayList<>();

    @AfterEach
    void closePool() {
        this.pool.close();
        assertNull(this.failure.get());
    }

    private TurnHandle admit(Turn turn) {
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, 0, turn);
        assertNotNull(handle);
        return handle;
    }

    /** An owner that counts its turns in permits. */
    private TurnHandle owner(Semaphore turns) {
        return this.admit((handle, worker) -> turns.release());
    }

    private static void awaitTurn(Semaphore turns) throws InterruptedException {
        assertTrue(turns.tryAcquire(LIMIT_SECONDS, TimeUnit.SECONDS), "the owner had no turn");
    }

    private static long farDeadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
    }

    private boolean capture(long section) {
        this.captured.add(section);
        return true;
    }

    @Test
    void aSectionIsCapturedOnceForAllWhoWait() throws InterruptedException {
        CaptureRequests requests = new CaptureRequests(8);
        Semaphore first = new Semaphore(0);
        Semaphore second = new Semaphore(0);
        assertTrue(requests.request(-1, this.owner(first)));
        assertTrue(requests.request(-1, this.owner(second)));
        assertTrue(requests.request(-1, null));

        requests.serve(this::capture, farDeadline());
        assertEquals(List.of(-1L), this.captured);
        awaitTurn(first);
        awaitTurn(second);

        requests.serve(this::capture, farDeadline());
        assertEquals(List.of(-1L), this.captured);
    }

    @Test
    void aPumpOutOfTimeServesOneAndLeavesTheRestInOrder() {
        CaptureRequests requests = new CaptureRequests(8);
        for (long section = 0; section < 3; section++) {
            requests.request(section, null);
        }

        long over = System.nanoTime() - 1;
        requests.serve(this::capture, over);
        assertEquals(List.of(0L), this.captured);
        requests.serve(this::capture, over);
        assertEquals(List.of(0L, 1L), this.captured);
        requests.serve(this::capture, farDeadline());
        assertEquals(List.of(0L, 1L, 2L), this.captured);
    }

    /** An owner that missed the section right before it was published asks while the host is at it. */
    @Test
    void aRequestDuringTheCaptureIsKeptForTheNextPump() throws InterruptedException {
        CaptureRequests requests = new CaptureRequests(8);
        Semaphore turns = new Semaphore(0);
        TurnHandle owner = this.owner(turns);
        requests.request(7, null);

        requests.serve(section -> {
            assertTrue(requests.request(section, owner));
            return this.capture(section);
        }, farDeadline());
        assertEquals(List.of(7L), this.captured);

        requests.serve(this::capture, farDeadline());
        assertEquals(List.of(7L, 7L), this.captured);
        awaitTurn(turns);
    }

    @Test
    void whoFindsNoRoomHasATurnToAskAgain() throws InterruptedException {
        CaptureRequests requests = new CaptureRequests(2);
        Semaphore turns = new Semaphore(0);
        assertTrue(requests.request(0, null));
        assertTrue(requests.request(1, null));
        assertFalse(requests.request(2, this.owner(turns)));
        assertTrue(requests.request(1, null), "a section that is already asked for needs no room");
        awaitTurn(turns);

        requests.serve(this::capture, farDeadline());
        assertEquals(List.of(0L, 1L), this.captured);
        assertTrue(requests.request(2, null));
        assertTrue(requests.request(3, null));
    }

    @Test
    void whoAsksForAnUnloadedChunkHasATurnToAskAgain() throws InterruptedException {
        CaptureRequests requests = new CaptureRequests(1);
        Semaphore turns = new Semaphore(0);
        requests.request(0, this.owner(turns));

        requests.serve(_ -> false, farDeadline());
        awaitTurn(turns);
        assertTrue(requests.request(1, null), "the request that failed still takes room");
    }

    @Test
    void nothingIsServedAfterTheClose() {
        CaptureRequests requests = new CaptureRequests(8);
        requests.request(0, null);
        requests.close();
        requests.close();
        assertFalse(requests.request(1, null));
        requests.serve(this::capture, farDeadline());
        assertEquals(List.of(), this.captured);
    }

    /** Owners on all workers walk through sections that the host captures only once they have missed them. */
    @Test
    void ownersGetThroughTerrainThatIsCapturedBehindTheirBack() throws InterruptedException {
        int owners = 16;
        int distance = 50;
        Publications publications = new Publications(1, 4, 8);
        PublishedColumns columns = new PublishedColumns(0, publications, publications.publisher(0));
        CaptureRequests requests = new CaptureRequests(4 * owners);
        CountDownLatch arrived = new CountDownLatch(owners);
        for (int i = 0; i < owners; i++) {
            Plan plan = publications.newPlan();
            int[] sectionX = {-distance / 2};
            this.admit((handle, worker) -> {
                plan.clear();
                if (columns.read(plan, sectionX[0], 0, 0) == null) {
                    requests.request(SectionPos.asLong(sectionX[0], 0, 0), handle);
                    return;
                }
                if (++sectionX[0] == distance / 2) {
                    arrived.countDown();
                    handle.retire();
                    return;
                }
                handle.signal();
            }).signal();
        }

        long deadline = farDeadline();
        while (!arrived.await(1, TimeUnit.MILLISECONDS)) {
            assertNull(this.failure.get());
            assertTrue(System.nanoTime() - deadline < 0, "an owner was forgotten");
            requests.serve(section -> {
                int x = SectionPos.x(section);
                if (!columns.isCaptured(x, 0, 0)) {
                    columns.open(x, 0);
                    columns.install(TerrainSection.air(x, 0, 0));
                }
                return true;
            }, deadline);
        }
    }
}
