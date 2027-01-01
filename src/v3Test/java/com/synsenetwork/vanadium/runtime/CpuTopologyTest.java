package com.synsenetwork.vanadium.runtime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CpuTopologyTest {
    private static final int CORES = 36;

    @TempDir
    private Path directory;
    private Path status;
    /** The calling thread's, where it may use less than the process. */
    private Path threadStatus;
    private Path nodes;

    /** Two sockets of 18 cores, whose second threads have the numbers from 36 on. */
    @BeforeEach
    void writeMachine() throws IOException {
        this.status = this.directory.resolve("status");
        this.threadStatus = this.directory.resolve("threadStatus");
        this.nodes = Files.createDirectory(this.directory.resolve("nodes"));
        Files.writeString(this.nodes.resolve("online"), "0-1\n");
        this.writeNode(0, "0-17,36-53");
        this.writeNode(1, "18-35,54-71");
        Files.writeString(this.directory.resolve("online"), "0-71\n");
        for (int cpu = 0; cpu < 2 * CORES; cpu++) {
            this.writeSiblings(cpu, cpu % CORES + "," + (cpu % CORES + CORES));
        }
    }

    private void writeSiblings(int cpu, String siblings) throws IOException {
        Path topology = Files.createDirectories(this.directory.resolve("cpu" + cpu).resolve("topology"));
        Files.writeString(topology.resolve("thread_siblings_list"), siblings + "\n");
    }

    private void writeNode(int node, String cpus) throws IOException {
        Path directory = Files.createDirectories(this.nodes.resolve("node" + node));
        Files.writeString(directory.resolve("cpulist"), cpus + "\n");
    }

    private void allow(String cpus) throws IOException {
        this.allow(this.status, cpus);
        this.allow(this.threadStatus, cpus);
    }

    private void allow(Path file, String cpus) throws IOException {
        Files.writeString(file,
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

    private List<CpuTopology.Core> usableCores() {
        return CpuTopology.usableCores(this.status, this.threadStatus, this.directory, this.nodes);
    }

    private static CpuTopology.Core core(int node, Integer... cpus) {
        return new CpuTopology.Core(node, List.of(cpus));
    }

    @Test
    void findsTheNodeOfEachCore() throws IOException {
        this.allow("0-71");
        List<CpuTopology.Core> cores = this.usableCores();
        assertEquals(CORES, cores.size());
        for (int i = 0; i < CORES; i++) {
            assertEquals(core(i < CORES / 2 ? 0 : 1, i, i + CORES), cores.get(i));
        }
    }

    /** The second node has one whole core and a single thread of another. */
    @Test
    void keepsOnlyTheUsableSiblings() throws IOException {
        this.allow("3,18,20,54");
        assertEquals(List.of(core(0, 3), core(1, 18, 54), core(1, 20)), this.usableCores());
    }

    @Test
    void theCallingThreadCanBeNarrowerThanTheProcess() throws IOException {
        this.allow("0-71");
        this.allow(this.threadStatus, "17,18,54");
        assertEquals(List.of(core(0, 17), core(1, 18, 54)), this.usableCores());
    }

    @Test
    void nodesNeedNotBeConsecutiveOrHaveCpus() throws IOException {
        Files.writeString(this.nodes.resolve("online"), "0,2,5\n");
        this.writeNode(2, "");
        this.writeNode(5, "18-35,54-71");
        this.allow("0,35");
        assertEquals(List.of(core(0, 0), core(5, 35)), this.usableCores());
    }

    @Test
    void offlineCpusAreNotUsable() throws IOException {
        this.allow("0-71");
        Files.writeString(this.directory.resolve("online"), "1,37\n");
        assertEquals(List.of(core(0, 1, 37)), this.usableCores());
    }

    @Test
    void aPlacementGetsNoGuesses() throws IOException {
        this.allow("");
        assertThrows(IllegalStateException.class, this::usableCores, "no CPU");

        this.allow("4,20");
        this.writeNode(1, "");
        assertThrows(IllegalStateException.class, this::usableCores, "a CPU without a node");

        this.writeNode(1, "18-35");
        this.writeSiblings(4, "5");
        assertThrows(IllegalStateException.class, this::usableCores, "a CPU that isn't its own sibling");

        this.writeSiblings(4, "four");
        assertThrows(IllegalStateException.class, this::usableCores, "no list");

        this.writeSiblings(4, "4");
        Files.delete(this.nodes.resolve("online"));
        assertThrows(IllegalStateException.class, this::usableCores, "no list of nodes");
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
