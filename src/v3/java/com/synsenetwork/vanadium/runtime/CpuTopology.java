package com.synsenetwork.vanadium.runtime;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;

/**
 * The physical cores that this process may run on, from Linux's files: of the CPUs in its cpuset or affinity mask,
 * those that are SMT siblings count once. CPU numbers say nothing about that: siblings are often half the machine
 * apart.
 */
final class CpuTopology {
    private static final String ALLOWED = "Cpus_allowed_list:";

    private CpuTopology() {
    }

    /** Null where the topology is unknown: not on Linux, or hidden by a container. */
    static @Nullable Integer cores() {
        return cores(Path.of("/proc/self/status"), Path.of("/sys/devices/system/cpu"));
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
                Path siblings = cpus.resolve("cpu" + cpu).resolve("topology").resolve("thread_siblings_list");
                BitSet core = parseList(Files.readString(siblings));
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

    private static BitSet allowed(Path status) throws IOException {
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
