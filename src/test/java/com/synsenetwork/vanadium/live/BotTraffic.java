package com.synsenetwork.vanadium.live;

import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import net.minecraft.network.protocol.game.GameProtocols;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/** What all bots together received and felt since the last {@link #take}. The bots' event loops write it. */
public final class BotTraffic {
    private static final double BYTES_PER_MEGABYTE = 1048576.0;
    private static final long NANOS_PER_MILLISECOND = 1_000_000;

    /** How long some of the bots waited for the server. */
    public static final class Delays {
        /** Reads of what the server flushed at once are a few microseconds apart. */
        private static final long SAME_FLUSH_NANOS = 5 * NANOS_PER_MILLISECOND;
        private static final long LONG_NANOS = 100 * NANOS_PER_MILLISECOND;

        private final String who;
        private final Histogram gaps = new Histogram();
        private final Histogram acknowledgements = new Histogram();

        private Delays(String who) {
            this.who = who;
        }

        /** Time between two reads of one client. */
        void gap(long nanos) {
            if (nanos <= SAME_FLUSH_NANOS) {
                return;
            }

            this.gaps.add(nanos);
            this.record("update gap", nanos);
        }

        /** Time from a client's block action to the server's acknowledgement. */
        void acknowledged(long nanos) {
            this.acknowledgements.add(nanos);
            this.record("block ack", nanos);
        }

        private void record(String kind, long nanos) {
            if (nanos >= LONG_NANOS) {
                new LongDelay(this.who, kind, nanos).commit();
            }
        }

        public Map<String, Number> take() {
            Map<String, Number> columns = this.gaps.take("update_gap");
            columns.putAll(this.acknowledgements.take("block_ack"));
            return columns;
        }
    }

    /** Play packets and their bytes on the wire, compressed where they are, by network ID. */
    public static final class Census {
        private static final int MAX_IDS = 256;

        private final AtomicLongArray packets = new AtomicLongArray(MAX_IDS);
        private final AtomicLongArray bytes = new AtomicLongArray(MAX_IDS);
        private volatile boolean isCounting;

        /** Packets only count from here to {@link #pause}. */
        public void resume() {
            this.isCounting = true;
        }

        public void pause() {
            this.isCounting = false;
        }

        void add(int id, int size) {
            if (!this.isCounting) {
                return;
            }

            this.packets.incrementAndGet(id);
            this.bytes.addAndGet(id, size);
        }

        /** Lines of {@code type,packets,bytes}, the most frequent first. */
        public List<String> lines() {
            Map<Integer, String> names = new HashMap<>();
            GameProtocols.CLIENTBOUND_TEMPLATE.details()
                    .listPackets((type, id) -> names.put(id, type.id().getPath()));
            List<Integer> seen = new ArrayList<>();
            for (int id = 0; id < MAX_IDS; id++) {
                if (this.packets.get(id) > 0) {
                    seen.add(id);
                }
            }
            seen.sort(Comparator.comparingLong(this.packets::get).reversed());

            List<String> lines = new ArrayList<>();
            for (int id : seen) {
                lines.add(names.get(id) + "," + this.packets.get(id) + "," + this.bytes.get(id));
            }
            return lines;
        }
    }

    /** Counts of whole milliseconds. The last bucket has everything from ten seconds up. */
    private static final class Histogram {
        private final AtomicIntegerArray buckets = new AtomicIntegerArray(10_001);

        void add(long nanos) {
            this.buckets.incrementAndGet((int) Math.min(nanos / NANOS_PER_MILLISECOND, this.buckets.length() - 1));
        }

        /** Columns for what was added since the last call; the maximum of nothing is -1. */
        Map<String, Number> take(String name) {
            int[] counts = new int[this.buckets.length()];
            long total = 0;
            int max = -1;
            for (int millis = 0; millis < counts.length; millis++) {
                counts[millis] = this.buckets.getAndSet(millis, 0);
                total += counts[millis];
                if (counts[millis] > 0) {
                    max = millis;
                }
            }

            Map<String, Number> columns = new LinkedHashMap<>();
            columns.put(name + "_count", total);
            columns.put(name + "_p50_ms", percentile(counts, total, 0.50));
            columns.put(name + "_p99_ms", percentile(counts, total, 0.99));
            columns.put(name + "_max_ms", max);
            return columns;
        }

        private static int percentile(int[] counts, long total, double percentile) {
            long rank = (long) (percentile * total);
            long seen = 0;
            for (int millis = 0; millis < counts.length; millis++) {
                seen += counts[millis];
                if (seen > rank) {
                    return millis;
                }
            }
            return 0;
        }
    }

    /**
     * A delay that a player notices. Its client records it once it is over, so a recording tells what happened then.
     */
    @Name("crowd.LongDelay")
    @Label("Long Delay")
    @Category("Vanadium")
    @StackTrace(false)
    private static final class LongDelay extends Event {
        @Label("Who")
        private final String who;

        @Label("Kind")
        private final String kind;

        @Label("Nanoseconds")
        private final long nanos;

        LongDelay(String who, String kind, long nanos) {
            this.who = who;
            this.kind = kind;
            this.nanos = nanos;
        }
    }

    private final LongAdder bytes = new LongAdder();
    private final LongAdder packets = new LongAdder();
    private final LongAdder corrections = new LongAdder();
    private final Census census = new Census();
    private final Delays crowd = new Delays("crowd");
    private final Delays travellers = new Delays("travellers");

    void received(int packets, long bytes) {
        this.packets.add(packets);
        this.bytes.add(bytes);
    }

    /** The server rejected a bot's move, or teleported it. */
    void corrected() {
        this.corrections.increment();
    }

    public Census census() {
        return this.census;
    }

    /** What the players of the crowd feel. */
    public Delays crowd() {
        return this.crowd;
    }

    /** What those players feel who left the crowd for new terrain. */
    public Delays travellers() {
        return this.travellers;
    }

    /** Columns of a window's row since the previous call, with the crowd's delays. */
    public Map<String, Number> take() {
        Map<String, Number> columns = new LinkedHashMap<>();
        columns.put("client_packets", this.packets.sumThenReset());
        columns.put("client_mb", this.bytes.sumThenReset() / BYTES_PER_MEGABYTE);
        columns.put("client_corrections", this.corrections.sumThenReset());
        columns.putAll(this.crowd.take());
        return columns;
    }
}
