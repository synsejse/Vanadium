package com.synsenetwork.vanadium.redstone;

import it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.Redstone;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;

/**
 * Copies the wires that one update can change into a {@link WireCircuit}. Power fades within fifteen steps, so these
 * are only the wires up to fourteen steps away, however long the line is. Other noted wires on the way come along with
 * their own surroundings. A wire beside terrain that isn't loaded stays out, and the circuit allows for every power it
 * can have. For one capture; server thread.
 */
final class CircuitCapture {
    private static final int MAX_STEPS = Redstone.SIGNAL_MAX - 1;
    private static final int ABSENT = -1;

    private final WireTerrain terrain;
    private final WireHost host;
    private final LongPredicate isNoted;
    private final int maxWires;

    private final LongArrayList positions = new LongArrayList();
    private final Long2IntOpenHashMap indices = new Long2IntOpenHashMap();
    private final LongArrayList seeds = new LongArrayList();

    /** By wire, how far away the nearest seed is. */
    private final IntArrayList steps = new IntArrayList();

    /** By wire, packed positions. Also has those that aren't in the circuit. */
    private final List<LongArrayList> readers = new ArrayList<>();

    /** Wires whose readers have to be looked at, again if a nearer seed was found. */
    private final IntArrayFIFOQueue queue = new IntArrayFIFOQueue();

    /**
     * @param isNoted  whether the wire at a packed position waits for its update
     * @param maxWires how many a circuit has at most. Wires beyond that keep their power for now, and are noted once
     *                 one beside them has changed
     */
    CircuitCapture(WireTerrain terrain, WireHost host, LongPredicate isNoted, int maxWires) {
        this.terrain = terrain;
        this.host = host;
        this.isNoted = isNoted;
        this.maxWires = maxWires;
        this.indices.defaultReturnValue(ABSENT);
    }

    /** The circuit around a wire that {@linkplain WireTerrain#hasInputs has its inputs}. */
    WireCircuit capture(BlockPos seed) {
        this.seeds.add(seed.asLong());
        this.add(seed, 0);
        while (!this.queue.isEmpty()) {
            int wire = this.queue.dequeueInt();
            int next = this.steps.getInt(wire) + 1;
            if (next > MAX_STEPS) {
                continue;
            }
            LongArrayList found = this.readers.get(wire);
            for (int i = 0; i < found.size(); i++) {
                this.reach(found.getLong(i), next);
            }
        }
        return this.copy();
    }

    private void reach(long position, int step) {
        int known = this.indices.get(position);
        if (known != ABSENT) {
            if (step < this.steps.getInt(known)) {
                this.steps.set(known, step);
                this.queue.enqueue(known);
            }
            return;
        }

        BlockPos pos = BlockPos.of(position);
        if (this.positions.size() == this.maxWires || !this.terrain.hasInputs(pos)) {
            return;
        }
        boolean isSeed = this.isNoted.test(position);
        if (isSeed) {
            this.seeds.add(position);
        }
        this.add(pos, isSeed ? 0 : step);
    }

    private void add(BlockPos pos, int step) {
        int wire = this.positions.size();
        this.positions.add(pos.asLong());
        this.indices.put(pos.asLong(), wire);
        this.steps.add(step);
        LongArrayList found = new LongArrayList();
        this.terrain.addReaders(pos, found);
        this.readers.add(found);
        this.queue.enqueue(wire);
    }

    private WireCircuit copy() {
        int size = this.positions.size();
        BlockState[] states = new BlockState[size];
        int[] sources = new int[size];
        int[] mostSources = new int[size];
        int[][] inside = new int[size][];
        LongArrayList feeders = new LongArrayList();
        for (int wire = 0; wire < size; wire++) {
            BlockPos pos = BlockPos.of(this.positions.getLong(wire));
            states[wire] = this.terrain.state(pos);
            inside[wire] = this.readersInside(wire);

            int source = this.host.blockSignal(pos);
            int most = source;
            feeders.clear();
            this.terrain.addFeeders(pos, feeders);
            for (int i = 0; i < feeders.size(); i++) {
                long feeder = feeders.getLong(i);
                if (this.indices.containsKey(feeder)) {
                    continue;
                }
                if (this.terrain.hasInputs(BlockPos.of(feeder))) {
                    source = Math.max(source, this.terrain.power(feeder) - 1);
                } else {
                    // Its power can be left over from what this circuit changes, and then must not keep it on.
                    most = Redstone.SIGNAL_MAX - 1;
                }
            }
            sources[wire] = source;
            mostSources[wire] = Math.max(source, most);
        }
        return new WireCircuit(this.positions.toLongArray(), states, sources, mostSources, inside,
                this.seeds.toLongArray());
    }

    private int[] readersInside(int wire) {
        IntArrayList inside = new IntArrayList();
        LongArrayList found = this.readers.get(wire);
        for (int i = 0; i < found.size(); i++) {
            int reader = this.indices.get(found.getLong(i));
            if (reader != ABSENT) {
                inside.add(reader);
            }
        }
        return inside.toIntArray();
    }
}
