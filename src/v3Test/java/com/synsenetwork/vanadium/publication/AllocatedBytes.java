package com.synsenetwork.vanadium.publication;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;

/** What a piece of code allocates on the calling thread, as the JVM counts it. */
public final class AllocatedBytes {
    /** The first runs also load classes and grow what is reused later. */
    private static final int RUNS = 10;

    private AllocatedBytes() {
    }

    /** The fewest bytes that one of several runs took. */
    public static long least(Runnable body) {
        ThreadMXBean threads = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        long least = Long.MAX_VALUE;
        for (int i = 0; i < RUNS; i++) {
            long before = threads.getCurrentThreadAllocatedBytes();
            body.run();
            least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
        }
        return least;
    }
}
