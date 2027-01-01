package com.synsenetwork.vanadium.runtime;

import com.synsenetwork.vanadium.runtime.CpuTopology.Core;
import com.synsenetwork.vanadium.runtime.NumaPlacement.Seat;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
final class NumaPlacementTest {
    private static final Path THREAD_STATUS = Path.of("/proc/thread-self/status");

    private static Core core(int node, Integer... cpus) {
        return new Core(node, List.of(cpus));
    }

    private static List<Seat> seats(int node, int... cpus) {
        List<Seat> seats = new ArrayList<>();
        for (int cpu : cpus) {
            seats.add(new Seat(node, cpu));
        }
        return seats;
    }

    private static List<Seat> join(List<Seat> first, List<Seat> second) {
        List<Seat> seats = new ArrayList<>(first);
        seats.addAll(second);
        return seats;
    }

    @Test
    void nodesShareTheWorkersAndSiblingsComeLast() {
        List<Core> cores = List.of(core(0, 0, 4), core(0, 1, 5), core(1, 2, 6), core(1, 3, 7));

        assertEquals(join(seats(0, 0), seats(1, 2)), NumaPlacement.seats(cores, 2));
        assertEquals(join(seats(0, 0, 1), seats(1, 2)), NumaPlacement.seats(cores, 3));
        assertEquals(join(seats(0, 0, 1), seats(1, 2, 3)), NumaPlacement.seats(cores, 4));
        assertEquals(join(seats(0, 0, 1, 4), seats(1, 2, 3)), NumaPlacement.seats(cores, 5));
        assertEquals(join(seats(0, 0, 1, 4, 5), seats(1, 2, 3, 6, 7)), NumaPlacement.seats(cores, 8));
    }

    /** The larger node's free cores go before the smaller one's siblings, which then even it out. */
    @Test
    void anUnevenNodeTakesWhatTheOtherHasNoRoomFor() {
        List<Core> cores = List.of(core(0, 0, 10), core(3, 1, 11), core(3, 2, 12), core(3, 3, 13));

        assertEquals(join(seats(0, 0), seats(3, 1, 2)), NumaPlacement.seats(cores, 3));
        assertEquals(join(seats(0, 0), seats(3, 1, 2, 3)), NumaPlacement.seats(cores, 4));
        assertEquals(join(seats(0, 0, 10), seats(3, 1, 2, 3)), NumaPlacement.seats(cores, 5));
        assertEquals(join(seats(0, 0, 10), seats(3, 1, 2, 3, 11)), NumaPlacement.seats(cores, 6));
    }

    /** As a cpuset can leave it. */
    @Test
    void coresCanHaveDifferentNumbersOfThreads() {
        List<Core> cores = List.of(core(0, 10), core(0, 11, 47), core(0, 48));

        assertEquals(seats(0, 10, 11, 48), NumaPlacement.seats(cores, 3));
        assertEquals(seats(0, 10, 11, 48, 47), NumaPlacement.seats(cores, 4));
    }

    @Test
    void refusesMoreWorkersThanCpus() {
        List<Core> cores = List.of(core(0, 0, 2), core(1, 1));
        IllegalStateException refusal = assertThrows(IllegalStateException.class,
                () -> NumaPlacement.seats(cores, 4));
        assertTrue(refusal.getMessage().contains("4 workers have 3 CPUs"), refusal.getMessage());
        assertThrows(IllegalStateException.class, () -> NumaPlacement.seats(cores, 0));
    }

    private static BitSet allowed() {
        try {
            return CpuTopology.allowed(THREAD_STATUS);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Moves real threads, with a worker for each CPU that this JVM may use. All of them run a turn at once, and Linux
     * says where. Needs {@code --enable-native-access=ALL-UNNAMED} as well.
     */
    @Test
    @EnabledIfSystemProperty(named = "vanadium.realPlacement", matches = "true")
    void linuxRunsEachWorkerOnItsCpuOnly() {
        BitSet before = allowed();
        int workers = 0;
        for (Core core : CpuTopology.usableCores()) {
            workers += core.cpus().size();
        }
        NumaPlacement placement = NumaPlacement.detect(workers);
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        AtomicReferenceArray<@Nullable BitSet> places = new AtomicReferenceArray<>(workers);

        try (TurnPool pool = TurnPool.placed(placement, workers, 1, (_, thrown) -> failure.set(thrown))) {
            CountDownLatch together = new CountDownLatch(workers);
            CountDownLatch ended = new CountDownLatch(workers);
            for (int home = 0; home < workers; home++) {
                Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, home, (_, worker) -> {
                    places.set(worker, allowed());
                    together.countDown();
                    await(together, "the workers did not run at once");
                    ended.countDown();
                })).signal();
            }
            await(ended, "a worker had no turn");
        }

        assertNull(failure.get());
        for (int worker = 0; worker < workers; worker++) {
            BitSet expected = new BitSet();
            expected.set(placement.cpu(worker));
            assertEquals(expected, places.get(worker), "worker " + worker);
        }
        assertEquals(before, allowed(), "the thread that started them moved as well");
    }
}
