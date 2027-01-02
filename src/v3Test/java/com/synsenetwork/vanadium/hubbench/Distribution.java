package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;

/**
 * How often which value came, in a fixed amount of memory however long a run takes. Values up to 127 are exact, and
 * larger ones are at most 1.6 % below what a quantile says. One thread at a time.
 */
final class Distribution {
    /** Each power of two is divided into so many steps. */
    private static final int STEPS = 64;
    private static final int STEP_BITS = Integer.numberOfTrailingZeros(STEPS);

    /** For every long that isn't negative. */
    private static final int BUCKETS = (Long.SIZE - STEP_BITS) * STEPS;

    private static final double NANOS_PER_MICRO = 1e3;

    private final long[] counts = new long[BUCKETS];
    private long count;
    private double sum;
    private long max;

    /** @param value not negative */
    void add(long value) {
        if (value < 0) {
            throw new IllegalArgumentException("a distribution has no place for " + value);
        }

        this.counts[bucket(value)]++;
        this.count++;
        this.sum += value;
        this.max = Math.max(this.max, value);
    }

    void addAll(Distribution other) {
        for (int i = 0; i < BUCKETS; i++) {
            this.counts[i] += other.counts[i];
        }
        this.count += other.count;
        this.sum += other.sum;
        this.max = Math.max(this.max, other.max);
    }

    private static int bucket(long value) {
        int shift = Math.max(0, Long.SIZE - 1 - Long.numberOfLeadingZeros(value) - STEP_BITS);
        return shift * STEPS + (int) (value >>> shift);
    }

    /** The largest value that has this bucket. */
    private static long last(int bucket) {
        int shift = Math.max(0, bucket / STEPS - 1);
        return (bucket - (long) shift * STEPS + 1 << shift) - 1;
    }

    long count() {
        return this.count;
    }

    /** 0 if there is no value. */
    long max() {
        return this.max;
    }

    /** 0 if there is no value. */
    double mean() {
        return this.count == 0 ? 0 : this.sum / this.count;
    }

    /** What at least this share of the values doesn't exceed, or 0 if there is no value. */
    long quantile(double share) {
        long wanted = Math.max(1, (long) Math.ceil(share * this.count));
        long seen = 0;
        for (int i = 0; i < BUCKETS; i++) {
            seen += this.counts[i];
            if (seen >= wanted) {
                return Math.min(last(i), this.max);
            }
        }
        return 0;
    }

    /** For values in nanoseconds. */
    JsonObject millis() {
        JsonObject json = new JsonObject();
        json.addProperty("count", this.count);
        if (this.count > 0) {
            json.addProperty("meanMs", roundedMillis(this.sum / this.count));
            json.addProperty("p50Ms", roundedMillis(this.quantile(0.5)));
            json.addProperty("p95Ms", roundedMillis(this.quantile(0.95)));
            json.addProperty("p99Ms", roundedMillis(this.quantile(0.99)));
            json.addProperty("maxMs", roundedMillis(this.max));
        }
        return json;
    }

    /** For values in nanoseconds of which many are below a microsecond. */
    JsonObject micros() {
        JsonObject json = new JsonObject();
        json.addProperty("count", this.count);
        if (this.count > 0) {
            json.addProperty("meanMicros", roundedMicros(this.mean()));
            json.addProperty("p50Micros", roundedMicros(this.quantile(0.5)));
            json.addProperty("p95Micros", roundedMicros(this.quantile(0.95)));
            json.addProperty("p99Micros", roundedMicros(this.quantile(0.99)));
            json.addProperty("maxMicros", roundedMicros(this.max));
        }
        return json;
    }

    /** For values that count something. */
    JsonObject counts() {
        JsonObject json = new JsonObject();
        json.addProperty("count", this.count);
        if (this.count > 0) {
            json.addProperty("mean", Math.round(this.sum / this.count * 1e3) / 1e3);
            json.addProperty("p1", this.quantile(0.01));
            json.addProperty("p50", this.quantile(0.5));
            json.addProperty("p99", this.quantile(0.99));
            json.addProperty("max", this.max);
        }
        return json;
    }

    /** To the nanosecond. */
    private static double roundedMicros(double nanos) {
        return Math.round(nanos) / NANOS_PER_MICRO;
    }

    /** To the microsecond. */
    static double roundedMillis(double nanos) {
        return Math.round(nanos / NANOS_PER_MICRO) / 1e3;
    }
}
