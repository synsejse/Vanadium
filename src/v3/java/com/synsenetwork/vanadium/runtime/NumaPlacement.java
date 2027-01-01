package com.synsenetwork.vanadium.runtime;

import com.synsenetwork.vanadium.runtime.CpuTopology.Core;
import com.synsenetwork.vanadium.turn.WorkerPlacement;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * One CPU for each worker, out of those that the process may use. The workers are spread evenly over the NUMA nodes as
 * far as these have room, and each has a physical core for itself while there are enough. Only then do SMT siblings
 * get one, too. What can't be placed like that stops the server instead of running somewhere else.
 *
 * <p>Only for a server that asks for it with {@code -Dvanadium.placement=true}. Memory isn't placed: that is the
 * collector's.
 */
public final class NumaPlacement implements WorkerPlacement {
    private static final String PROPERTY = "vanadium.placement";

    /** A worker's place. */
    record Seat(int node, int cpu) {
    }

    /** By worker. */
    private final List<Seat> seats;
    private final ThreadAffinity affinity;

    private NumaPlacement(List<Seat> seats, ThreadAffinity affinity) {
        this.seats = seats;
        this.affinity = affinity;
    }

    /**
     * {@link #detect} if the property asks for it, or null, without looking at the machine.
     *
     * @throws IllegalArgumentException if the property is neither true nor false
     * @throws IllegalStateException    if so many workers can't be placed here, with the reason
     */
    public static @Nullable NumaPlacement detectIfRequested(int workers) {
        return isRequested(System.getProperty(PROPERTY)) ? detect(workers) : null;
    }

    /**
     * Apart from {@link #detectIfRequested} for tests.
     *
     * @param text the property's value, or null where it isn't set
     */
    static boolean isRequested(@Nullable String text) {
        return switch (text) {
            case null -> false;
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(
                    "-D" + PROPERTY + " must be true or false, not '" + text + "'");
        };
    }

    /**
     * For this process, as the calling thread is allowed to run now. The same thread has to start the workers, which
     * inherit what it may use.
     *
     * @throws IllegalStateException if so many workers can't be placed here, with the reason
     */
    public static NumaPlacement detect(int workers) {
        ThreadAffinity affinity = ThreadAffinity.open();
        return new NumaPlacement(seats(CpuTopology.usableCores(), workers), affinity);
    }

    /** Apart from {@link #detect} for tests. */
    static List<Seat> seats(List<Core> cores, int workers) {
        int cpuCount = 0;
        for (Core core : cores) {
            cpuCount += core.cpus().size();
        }
        if (workers < 1 || workers > cpuCount) {
            throw new IllegalStateException("NUMA placement needs a CPU for each worker, but " + workers
                    + " workers have " + cpuCount + " CPUs: change -Dvanadium.workers or the process's CPUs");
        }

        List<Seat> seats = new ArrayList<>(workers);
        Map<Integer, Integer> seated = new TreeMap<>();
        for (int sibling = 0; seats.size() < workers; sibling++) {
            Map<Integer, Deque<Integer>> free = new TreeMap<>();
            for (Core core : cores) {
                if (core.cpus().size() > sibling) {
                    free.computeIfAbsent(core.node(), _ -> new ArrayDeque<>()).add(core.cpus().get(sibling));
                }
            }

            while (seats.size() < workers && !free.isEmpty()) {
                int node = emptiest(free.keySet(), seated);
                Deque<Integer> cpus = free.get(node);
                seats.add(new Seat(node, cpus.remove()));
                seated.merge(node, 1, Integer::sum);
                if (cpus.isEmpty()) {
                    free.remove(node);
                }
            }
        }

        // Node by node. Some work picks every second or fourth worker, which would all be on one node otherwise.
        seats.sort(Comparator.comparingInt(Seat::node));
        return List.copyOf(seats);
    }

    /** The node with the fewest workers, and of several the first. */
    private static int emptiest(Iterable<Integer> nodes, Map<Integer, Integer> seated) {
        int emptiest = -1;
        int fewest = Integer.MAX_VALUE;
        for (int node : nodes) {
            int workers = seated.getOrDefault(node, 0);
            if (workers < fewest) {
                emptiest = node;
                fewest = workers;
            }
        }
        return emptiest;
    }

    @Override
    public int workerCount() {
        return this.seats.size();
    }

    @Override
    public int node(int worker) {
        return this.seats.get(worker).node();
    }

    /** The CPU that the worker is tied to. */
    public int cpu(int worker) {
        return this.seats.get(worker).cpu();
    }

    @Override
    public void enter(int worker) {
        this.affinity.pin(this.cpu(worker));
    }

    /** For the startup log. */
    public String describe() {
        Map<Integer, BitSet> nodes = new TreeMap<>();
        for (Seat seat : this.seats) {
            nodes.computeIfAbsent(seat.node(), _ -> new BitSet()).set(seat.cpu());
        }

        StringJoiner text = new StringJoiner("; ");
        nodes.forEach((node, cpus) ->
                text.add("NUMA node " + node + ": " + cpus.cardinality() + " workers on the CPUs " + cpus));
        return text.toString();
    }
}
