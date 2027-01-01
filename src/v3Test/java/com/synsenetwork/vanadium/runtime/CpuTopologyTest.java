package com.synsenetwork.vanadium.runtime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CpuTopologyTest {
    private static final int CORES = 36;

    @TempDir
    private Path directory;
    private Path status;

    /** Two sockets of 18 cores, whose second threads have the numbers from 36 on. */
    @BeforeEach
    void writeMachine() throws IOException {
        this.status = this.directory.resolve("status");
        Files.writeString(this.directory.resolve("online"), "0-71\n");
        for (int cpu = 0; cpu < 2 * CORES; cpu++) {
            this.writeSiblings(cpu, cpu % CORES + "," + (cpu % CORES + CORES));
        }
    }

    private void writeSiblings(int cpu, String siblings) throws IOException {
        Path topology = Files.createDirectories(this.directory.resolve("cpu" + cpu).resolve("topology"));
        Files.writeString(topology.resolve("thread_siblings_list"), siblings + "\n");
    }

    private void allow(String cpus) throws IOException {
        Files.writeString(this.status,
                "Name:\tjava\nCpus_allowed:\tff\nCpus_allowed_list:\t" + cpus + "\nThreads:\t1\n");
    }

    @Test
    void siblingsCountOnce() throws IOException {
        this.allow("0-71");
        assertEquals(36, CpuTopology.cores(this.status, this.directory));
    }

    @Test
    void onlyCoresOfTheCpusetCount() throws IOException {
        this.allow("10-17,46-53");
        assertEquals(8, CpuTopology.cores(this.status, this.directory), "both threads of eight cores");
        this.allow("10-17");
        assertEquals(8, CpuTopology.cores(this.status, this.directory), "one thread of each");
        this.allow("3,39");
        assertEquals(1, CpuTopology.cores(this.status, this.directory));
    }

    @Test
    void cpusThatAreOfflineDoNotCount() throws IOException {
        Files.writeString(this.directory.resolve("online"), "0-3\n");
        this.allow("0-255");
        assertEquals(4, CpuTopology.cores(this.status, this.directory));
    }

    @Test
    void hiddenTopologyIsUnknown() throws IOException {
        assertNull(CpuTopology.cores(this.status, this.directory), "no status");

        this.allow("0-71");
        this.writeSiblings(5, "");
        assertNull(CpuTopology.cores(this.status, this.directory), "a CPU without siblings, not even itself");

        Files.delete(this.directory.resolve("online"));
        assertNull(CpuTopology.cores(this.status, this.directory), "no list of CPUs");
    }

    @Test
    void parsesTheKernelsLists() {
        BitSet expected = new BitSet();
        expected.set(0);
        expected.set(4, 7);
        expected.set(70);
        assertEquals(expected, CpuTopology.parseList(" 0,4-6,70\n"));
        assertTrue(CpuTopology.parseList("\n").isEmpty());
    }
}
