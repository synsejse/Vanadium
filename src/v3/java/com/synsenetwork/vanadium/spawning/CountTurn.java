package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Counts the mobs around the players of one level on the workers. It keeps its own copy of every chunk's numbers, which
 * each {@link CountRequest} brings up to date, and does a slice of the work in each turn. There is at most one request
 * at a time, so nothing piles up while a count takes long.
 *
 * <p>It only reads what it was given and changes nothing in the world, so it also finishes a count that
 * {@code /tick freeze} has overtaken.
 */
final class CountTurn implements Turn {
    /** In one turn. Chosen, not measured. */
    private static final int MAX_COLUMNS = 1024;
    private static final int MAX_PLAYERS = 32;

    /** The level's name, for reports. */
    private final String level;

    /** Set by the server thread, and taken by the turn that begins with it. */
    private final AtomicReference<@Nullable CountRequest> requested = new AtomicReference<>();

    private volatile CountGate gate = CountGate.OPEN;
    private volatile @Nullable SpawnCensus census;

    /** The rest is the turns'. Only chunks with counted mobs, and with charges, by packed position. */
    private final Long2ObjectOpenHashMap<ColumnCount> columns = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<MobCharge[]> charges = new Long2ObjectOpenHashMap<>();

    private ChargeField field = ChargeField.EMPTY;
    private boolean chargesChanged;

    /** What is being counted, or null. */
    private @Nullable CountRequest current;
    private int nextColumn;
    private @Nullable PlayerCaps caps;

    CountTurn(String level) {
        this.level = level;
    }

    /** Any thread. */
    void setGate(CountGate gate) {
        this.gate = gate;
    }

    /** The newest finished count, or null before the first. Any thread. */
    @Nullable SpawnCensus census() {
        return this.census;
    }

    /** Server thread, once the request before is answered. The caller signals the owner. */
    void request(CountRequest request) {
        if (!this.requested.compareAndSet(null, request)) {
            throw new IllegalStateException("the count before this one has not begun");
        }
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        CountRequest request = this.current;
        if (request == null) {
            request = this.requested.getAndSet(null);
            if (request == null) {
                return;
            }
            this.current = request;
            this.nextColumn = 0;
            this.caps = new PlayerCaps(request.players());
            this.gate.counting();
        }

        if (this.nextColumn < request.columns().length) {
            this.updateColumns(request);
            handle.signal();
            return;
        }

        PlayerCaps caps = this.caps;
        for (int i = 0; i < MAX_PLAYERS && !caps.isComplete(); i++) {
            caps.countNext(this.columns);
        }
        if (!caps.isComplete()) {
            handle.signal();
            return;
        }

        if (this.chargesChanged) {
            this.field = ChargeField.of(this.charges);
            this.chargesChanged = false;
        }
        this.current = null;
        this.caps = null;
        this.census = new SpawnCensus(request.revision(), caps, this.field);
    }

    private void updateColumns(CountRequest request) {
        int end = Math.min(request.columns().length, this.nextColumn + MAX_COLUMNS);
        for (; this.nextColumn < end; this.nextColumn++) {
            long position = request.columns()[this.nextColumn];
            ColumnCount count = request.counts()[this.nextColumn];
            if (count == null) {
                this.columns.remove(position);
            } else {
                this.columns.put(position, count);
            }

            MobCharge[] before = count == null || count.charges().length == 0
                    ? this.charges.remove(position)
                    : this.charges.put(position, count.charges());
            MobCharge[] now = this.charges.get(position);
            this.chargesChanged |= before != now;
        }
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the count of mobs for natural spawning in " + this.level;
    }
}
