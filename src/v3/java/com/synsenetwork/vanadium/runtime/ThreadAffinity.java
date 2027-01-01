package com.synsenetwork.vanadium.runtime;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout.PathElement;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.BitSet;

/**
 * Ties the calling thread to one CPU, through the C library of Linux on x86-64. It changes no other thread. Those that
 * the thread starts afterwards inherit its CPU, as Linux has it.
 */
final class ThreadAffinity {
    static final String FLAG = "--enable-native-access=ALL-UNNAMED";

    /** What the two functions take for the thread that calls them. */
    private static final int CALLING_THREAD = 0;
    /** Room for 8,192 CPUs, the most that Linux supports there. It refuses a mask that is shorter than its own. */
    private static final long MASK_BYTES = 1_024;

    private static final StructLayout CAPTURED = Linker.Option.captureStateLayout();
    private static final long ERRNO = CAPTURED.byteOffset(PathElement.groupElement("errno"));

    private final MethodHandle get = function("sched_getaffinity");
    private final MethodHandle set = function("sched_setaffinity");

    private ThreadAffinity() {
    }

    /** @throws IllegalStateException if this JVM can't do it, with what to change */
    static ThreadAffinity open() {
        requireSupport(System.getProperty("os.name"), System.getProperty("os.arch"),
                ThreadAffinity.class.getModule().isNativeAccessEnabled());
        return new ThreadAffinity();
    }

    /** Apart from {@link #open} for tests. */
    static void requireSupport(String system, String architecture, boolean nativeAccess) {
        if (!system.equals("Linux") || !architecture.equals("amd64")) {
            throw new IllegalStateException("NUMA placement needs Linux on x86-64, not " + system + " on "
                    + architecture);
        }
        if (!nativeAccess) {
            throw new IllegalStateException("NUMA placement needs native access: add " + FLAG + " to the JVM flags");
        }
    }

    /** Both have the same parameters: a thread, the mask's size in bytes and the mask. */
    @SuppressWarnings("restricted") // Whoever wants the placement allows it with the flag.
    private static MethodHandle function(String name) {
        Linker linker = Linker.nativeLinker();
        MemorySegment address = linker.defaultLookup().find(name).orElseThrow(
                () -> new IllegalStateException("NUMA placement needs " + name + ", which this C library lacks"));
        return linker.downcallHandle(address, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG, ValueLayout.ADDRESS), Linker.Option.captureCallState("errno"));
    }

    /**
     * Ties the calling thread to a CPU that it may already use, and checks that it is.
     *
     * @throws IllegalStateException if it isn't
     */
    void pin(int cpu) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment captured = arena.allocate(CAPTURED);
            MemorySegment mask = arena.allocate(MASK_BYTES, Long.BYTES);

            // Linux would also allow what whoever started the thread was kept from.
            call("sched_getaffinity", this.get, captured, mask);
            BitSet inherited = cpus(mask);
            if (!inherited.get(cpu)) {
                throw new IllegalStateException("CPU " + cpu + " is not among those that the thread may use: "
                        + inherited);
            }

            mask.fill((byte) 0);
            mask.setAtIndex(ValueLayout.JAVA_LONG, cpu / Long.SIZE, 1L << cpu);
            call("sched_setaffinity", this.set, captured, mask);

            mask.fill((byte) 0);
            call("sched_getaffinity", this.get, captured, mask);
            BitSet actual = cpus(mask);
            if (actual.cardinality() != 1 || !actual.get(cpu)) {
                throw new IllegalStateException("Linux put the thread on the CPUs " + actual + " instead of " + cpu);
            }
        }
    }

    private static BitSet cpus(MemorySegment mask) {
        return BitSet.valueOf(mask.toArray(ValueLayout.JAVA_LONG));
    }

    private static void call(String name, MethodHandle function, MemorySegment captured, MemorySegment mask) {
        int result;
        try {
            result = (int) function.invokeExact(captured, CALLING_THREAD, MASK_BYTES, mask);
        } catch (Throwable t) {
            // The handle declares everything, and C throws nothing.
            throw new IllegalStateException(name + " can't be called", t);
        }
        if (result != 0) {
            throw new IllegalStateException(name + " failed with errno " + captured.get(ValueLayout.JAVA_INT, ERRNO));
        }
    }
}
