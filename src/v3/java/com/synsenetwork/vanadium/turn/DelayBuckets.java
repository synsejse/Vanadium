package com.synsenetwork.vanadium.turn;

/**
 * Divides delays in nanoseconds into a fixed number of buckets, so that each {@link TurnWorker} can count its own in
 * little memory. A bucket's last delay is at most an eighth above any other in it. Any thread.
 */
final class DelayBuckets {
    /** Each power of two is divided into so many steps. */
    private static final int STEPS = 8;
    private static final int STEP_BITS = Integer.numberOfTrailingZeros(STEPS);

    /** For every long that isn't negative. */
    static final int COUNT = (Long.SIZE - STEP_BITS) * STEPS;

    private DelayBuckets() {
    }

    /** @param nanos not negative */
    static int of(long nanos) {
        int shift = Math.max(0, Long.SIZE - 1 - Long.numberOfLeadingZeros(nanos) - STEP_BITS);
        return shift * STEPS + (int) (nanos >>> shift);
    }

    /** The longest delay that has this bucket, in nanoseconds. */
    static long last(int bucket) {
        int shift = Math.max(0, bucket / STEPS - 1);
        return (bucket - (long) shift * STEPS + 1 << shift) - 1;
    }
}
