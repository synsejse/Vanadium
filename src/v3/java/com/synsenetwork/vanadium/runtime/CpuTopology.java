package com.synsenetwork.vanadium.runtime;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The physical cores that this process may run on, from Linux's files: of the CPUs in its cpuset or affinity mask,
 * those that are SMT siblings count once. CPU numbers say nothing about that: siblings are often half the machine
 * apart. Nor do they name the NUMA node, which Linux lists as well.
 */
final class CpuTopology {
    private static final String ALLOWED = "Cpus_allowed_list:";

    private static final Path STATUS = Path.of("/proc/self/status");
    private static final Path CPUS = Path.of("/sys/devices/system/cpu");

    /**
     * A physical core.
     *
     * @param node its NUMA node
     * @param cpus the SMT siblings that may be used, ascending and at least one
     */
    record Core(int node, List<Integer> cpus) {
    }

    private CpuTopology() {
    }

    /** Null where the topology is unknown: not on Linux, or hidden by a container. */
    static @Nullable Integer cores() {
        return cores(STATUS, CPUS);
    }

    /**
     * For tests, which have files of their own.
     *
     * @param status a process's {@code status} in {@code /proc}
     * @param cpus   the directory with {@code online} and one directory per CPU
     */
    static @Nullable Integer cores(Path status, Path cpus) {
        try {
            BitSet usable = allowed(status);
            // Without a cpuset the mask has all CPUs that could ever be plugged in.
            usable.and(parseList(Files.readString(cpus.resolve("online"))));

            Set<BitSet> cores = new HashSet<>();
            for (int cpu = usable.nextSetBit(0); cpu >= 0; cpu = usable.nextSetBit(cpu + 1)) {
                BitSet core = siblings(cpus, cpu);
                if (core.isEmpty()) {
                    return null;
                }
                cores.add(core);
            }
            return cores.isEmpty() ? null : cores.size();
        } catch (IOException _) {
            return null;
        }
    }

    /**
     * The cores that the calling thread may run on, by node. Its affinity can be narrower than the process's, and the
     * threads that it starts inherit it.
     *
     * @throws IllegalStateException if Linux doesn't say, because a placement can't do with a guess
     */
    static List<Core> usableCores() {
        return usableCores(STATUS, Path.of("/proc/thread-self/status"), CPUS, Path.of("/sys/devices/system/node"));
    }

    /**
     * For tests, which have files of their own.
     *
     * @param process the process's {@code status} in {@code /proc}
     * @param thread  the calling thread's
     * @param cpus    the directory with {@code online} and one directory per CPU
     * @param nodes   the directory with {@code online} and one directory per NUMA node
     */
    static List<Core> usableCores(Path process, Path thread, Path cpus, Path nodes) {
        try {
            BitSet usable = allowed(process);
            usable.and(allowed(thread));
            usable.and(parseList(Files.readString(cpus.resolve("online"))));
            if (usable.isEmpty()) {
                throw new IllegalStateException("Linux lists no online CPU that this thread may use");
            }

            List<Core> cores = new ArrayList<>();
            BitSet online = parseList(Files.readString(nodes.resolve("online")));
            for (int node = online.nextSetBit(0); node >= 0; node = online.nextSetBit(node + 1)) {
                // Empty for a node that has only memory.
                BitSet local = parseList(Files.readString(nodes.resolve("node" + node).resolve("cpulist")));
                local.and(usable);
                usable.andNot(local);

                while (!local.isEmpty()) {
                    int cpu = local.nextSetBit(0);
                    BitSet core = siblings(cpus, cpu);
                    core.and(local);
                    if (!core.get(cpu)) {
                        throw new IllegalStateException("Linux doesn't list CPU " + cpu + " among its own siblings");
                    }
                    cores.add(new Core(node, core.stream().boxed().toList()));
                    local.andNot(core);
                }
            }
            if (!usable.isEmpty()) {
                throw new IllegalStateException("Linux lists no NUMA node for the CPUs " + usable);
            }
            return cores;
        } catch (IOException | NumberFormatException e) {
            throw new IllegalStateException("The CPUs and NUMA nodes of this machine can't be read: " + e, e);
        }
    }

    private static BitSet siblings(Path cpus, int cpu) throws IOException {
        Path topology = cpus.resolve("cpu" + cpu).resolve("topology");
        return parseList(Files.readString(topology.resolve("thread_siblings_list")));
    }

    /** The CPUs in a {@code status} file's affinity mask, which the kernel keeps within the cpuset. */
    static BitSet allowed(Path status) throws IOException {
        for (String line : Files.readAllLines(status)) {
            if (line.startsWith(ALLOWED)) {
                return parseList(line.substring(ALLOWED.length()));
            }
        }
        return new BitSet();
    }

    /** The kernel's list format, such as {@code 10-17,46-53}. */
    static BitSet parseList(String list) {
        BitSet cpus = new BitSet();
        String trimmed = list.strip();
        if (trimmed.isEmpty()) {
            return cpus;
        }

        for (String range : trimmed.split(",")) {
            int dash = range.indexOf('-');
            int first = Integer.parseInt(dash < 0 ? range : range.substring(0, dash));
            int last = dash < 0 ? first : Integer.parseInt(range.substring(dash + 1));
            cpus.set(first, last + 1);
        }
        return cpus;
    }
}
