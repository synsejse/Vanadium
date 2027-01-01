package com.synsenetwork.vanadium.redstone;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * The power of one level's redstone dust. An update that vanilla would spread from wire to wire at once is only noted.
 * {@link #pump} copies the wires around it into a {@link WireCircuit}, which a turn solves, and a later one installs
 * the result. All updates until then share one circuit, and circuits that don't meet don't wait for each other. What a
 * pump does is limited and the chunks take turns, so a large contraption doesn't hold up the level or other dust.
 *
 * <p>The live blocks stay the truth. A result is only installed if each of its wires still has the state that was
 * copied, and none was noted since. Otherwise its wires are noted again. Every block around the wires that changed
 * hears of it once, when all have their power.
 *
 * <p>The server thread never waits for a chunk. A wire whose power depends on one that is missing, or whose change
 * could reach into one, keeps its power and waits by itself. The chunks around it are requested, and it is noted again
 * once they are there. Wires whose power is certain without them don't wait along.
 *
 * <p>A solution changes nothing in the world and has no clock, so dust also follows its sources while the game is
 * frozen, as it does in vanilla. {@link #close} finishes every update before the last save. A save before that can have
 * unfinished ones, which it keeps as scheduled ticks of the wires. {@link #resume} takes them back when the chunk is
 * loaded again, and vanilla ignores them. A chunk is saved once more without them as soon as they are done.
 *
 * <p>One per level, which closes it. Server thread, except {@link #progress}.
 */
public final class RedstoneTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Chosen, not measured. Dust on a flat floor has 421 wires within reach of one update. */
    private static final int MAX_WIRES = 1024;

    /** After this much time a pump stops installing, and then capturing, with the circuit it is at. Not measured. */
    private static final long PUMP_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /** How many circuits have a turn or its result at a time. Other wires stay noted. Chosen, not measured. */
    static final int MAX_SENT = 256;

    /** How many of the chunks that wait for terrain a pump looks at. Chosen, not measured. */
    static final int MAX_TERRAIN_CHECKS = 64;

    /**
     * In pumps, of which a tick has three: after a third of the time for which {@link LiveWires} keeps terrain. That
     * can be over before the last chunk has been generated, and then nobody would load it any more.
     */
    static final int REQUEST_PUMPS = 300;

    /** So often a circuit's wires can change before its turn is done. Then the server thread doesn't wait for one. */
    static final int MAX_REFUSALS = 4;

    /** How often {@link #close} follows what the blocks around the wires do, before it leaves that to Minecraft. */
    private static final int MAX_CLOSING_ROUNDS = 16;

    /** @param refusals how many circuits of these wires were refused one after the other */
    private record Sent(CircuitTurn turn, TurnHandle handle, int refusals) {
    }

    /** The wires of one chunk that wait for terrain. */
    private static final class Waiting {
        /** Packed positions. */
        private final LongOpenHashSet wires = new LongOpenHashSet();

        /** The value of {@link #pumps} when the terrain was last requested. */
        private long requestedAt;
    }

    private final WireHost host;
    private final TurnPool turns;
    private final int maxWires;
    private final WireTerrain terrain;

    private final NotedWires noted = new NotedWires();

    /** By {@link CircuitTurn#number}, the oldest first. */
    private final Long2ObjectLinkedOpenHashMap<Sent> sent = new Long2ObjectLinkedOpenHashMap<>();

    /** Turns that are done, so that a pump needn't look at the others. Workers add to it. */
    private final Queue<CircuitTurn> solved = new ConcurrentLinkedQueue<>();

    /** In how many circuits of {@link #sent} each wire is, by packed position. Has only those that are in one. */
    private final Long2IntOpenHashMap sentWires = new Long2IntOpenHashMap();

    /**
     * For wires that are in {@link #sentWires} and were noted since: the number of the last circuit that doesn't know
     * of it. That has to outlast the note, which ends as soon as somebody has looked at the wire.
     */
    private final Long2LongOpenHashMap outdated = new Long2LongOpenHashMap();

    /**
     * Wires that wait for terrain, by the packed chunk that they are in, the one to look at next first. Each of these
     * chunks is requested with those around it until all are there.
     */
    private final Long2ObjectLinkedOpenHashMap<Waiting> waiting = new Long2ObjectLinkedOpenHashMap<>();

    /** All wires in {@link #noted} and {@link #waiting}, and the seeds of {@link #sent}. */
    private final UnfinishedWires unfinished = new UnfinishedWires();

    /** How many there have been. */
    private long pumps;

    /** The number of the newest circuit. The first one has 1. */
    private long lastNumber;

    /** Set when {@link #close} begins. No circuit gets a turn any more. */
    private boolean closing;
    private boolean closed;
    private boolean warnedOfFullPool;

    private final LongAdder solvedByTurns = new LongAdder();
    private final LongAdder installedFromTurns = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private final LongAdder solvedByHost = new LongAdder();
    private final LongAdder waited = new LongAdder();
    private final LongAdder handedBack = new LongAdder();

    public RedstoneTurns(VanadiumServer server, ServerLevel level) {
        this(new LiveWires(level), server.turns(), MAX_WIRES);
    }

    /** For tests, which have no level. */
    RedstoneTurns(WireHost host, TurnPool turns, int maxWires) {
        this.host = host;
        this.turns = turns;
        this.maxWires = maxWires;
        this.terrain = new WireTerrain(host);
    }

    /** Any thread. */
    public RedstoneProgress progress() {
        return new RedstoneProgress(this.solvedByTurns.sum(), this.installedFromTurns.sum(), this.refused.sum(),
                this.solvedByHost.sum(), this.waited.sum(), this.handedBack.sum());
    }

    /** In place of vanilla's update of a wire whose surroundings have changed. False if vanilla has to do it. */
    public boolean defer(BlockPos pos) {
        if (this.closed) {
            return false;
        }

        long wire = pos.asLong();
        if (this.note(wire, 0)) {
            this.host.markUnsaved(WireTerrain.chunkOf(wire));
        }
        return true;
    }

    /** Returns false if the wire is noted already. */
    private boolean note(long wire, int refusals) {
        if (!this.noted.add(wire, refusals)) {
            return false;
        }

        this.unfinished.add(wire);
        return true;
    }

    /** Whether every update is done. */
    boolean isIdle() {
        return this.unfinished.isEmpty();
    }

    /** Installs what turns have solved, and gives turns to what was noted. Several times in each tick of the level. */
    public void pump() {
        if (!this.closed) {
            this.pumps++;
            this.noteSurrounded(PUMP_NANOS);
            this.installSolved(PUMP_NANOS);
            this.captureNoted(PUMP_NANOS);
            this.unfinished.outdateSaves(this.host);
        }
    }

    /** Ends the waiting of wires whose terrain is there, and keeps the terrain of others requested. */
    private void noteSurrounded(long maxNanos) {
        if (this.waiting.isEmpty()) {
            return;
        }

        long start = System.nanoTime();
        for (int left = Math.min(this.waiting.size(), MAX_TERRAIN_CHECKS); left > 0; left--) {
            long chunk = this.waiting.firstLongKey();
            if (this.terrain.isSurrounded(chunk)) {
                for (LongIterator wires = this.waiting.removeFirst().wires.iterator(); wires.hasNext(); ) {
                    long wire = wires.nextLong();
                    this.note(wire, 0);
                    this.unfinished.remove(wire);
                }
            } else {
                Waiting missing = this.waiting.getAndMoveToLast(chunk);
                if (this.pumps - missing.requestedAt >= REQUEST_PUMPS) {
                    this.request(chunk, missing);
                }
            }
            if (System.nanoTime() - start >= maxNanos) {
                return;
            }
        }
    }

    private void request(long chunk, Waiting missing) {
        missing.requestedAt = this.pumps;
        this.host.request(chunk);
    }

    /** Lets a wire keep its power until its chunk and those around it are there. */
    private void awaitTerrain(long wire) {
        long chunk = WireTerrain.chunkOf(wire);
        Waiting missing = this.waiting.get(chunk);
        if (missing == null) {
            missing = new Waiting();
            this.waiting.put(chunk, missing);
            this.request(chunk, missing);
        }
        if (missing.wires.add(wire)) {
            this.unfinished.add(wire);
            this.waited.increment();
            this.host.markUnsaved(chunk);
        }
    }

    private void installSolved(long maxNanos) {
        long start = System.nanoTime();
        for (CircuitTurn turn = this.solved.poll(); turn != null; turn = this.solved.poll()) {
            Sent next = this.sent.remove(turn.number());
            if (this.isCurrent(next)) {
                this.take(next);
                this.install(turn.circuit(), turn.powers());
                this.installedFromTurns.increment();
            } else {
                this.refuse(next);
            }
            if (System.nanoTime() - start >= maxNanos) {
                return;
            }
        }
    }

    private boolean isCurrent(Sent solved) {
        WireCircuit circuit = solved.turn.circuit();
        for (int wire = 0; wire < circuit.size(); wire++) {
            long position = circuit.positions()[wire];
            BlockPos pos = BlockPos.of(position);
            if (this.noted.contains(position) || this.outdated.get(position) >= solved.turn.number()
                    || !this.terrain.hasInputs(pos) || this.terrain.state(pos) != circuit.states()[wire]) {
                return false;
            }
        }
        return true;
    }

    /** Ends the turn of a circuit that is no longer in {@link #sent}. */
    private void take(Sent taken) {
        taken.handle.retire();
        for (long wire : taken.turn.circuit().positions()) {
            if (this.sentWires.addTo(wire, -1) == 1) {
                this.sentWires.remove(wire);
                this.outdated.remove(wire);
            }
        }
        for (long seed : taken.turn.circuit().seeds()) {
            this.unfinished.remove(seed);
        }
    }

    private void install(WireCircuit circuit, int[] powers) {
        this.host.install(circuit, this.keepUnfinished(circuit, powers));
        // The circuit's own wires heard nothing. Another one that has some of them too may have older feeders.
        for (long wire : circuit.positions()) {
            if (this.sentWires.containsKey(wire)) {
                this.note(wire, 0);
            }
        }
    }

    /**
     * The powers to install. Wires that are undecided, or that could tell blocks in missing terrain of their change,
     * get the one that they have and wait. The others are right whatever those turn out to be.
     */
    private int[] keepUnfinished(WireCircuit circuit, int[] solved) {
        int[] powers = solved.clone();
        // Most circuits are in one chunk or two, so the answer for the last one is kept.
        long lastChunk = ChunkPos.INVALID_CHUNK_POS;
        boolean isSurrounded = false;
        for (int wire = 0; wire < powers.length; wire++) {
            if (powers[wire] == circuit.powerBefore(wire)) {
                continue;
            }

            long position = circuit.positions()[wire];
            long chunk = WireTerrain.chunkOf(position);
            if (chunk != lastChunk) {
                lastChunk = chunk;
                isSurrounded = this.terrain.isSurrounded(chunk);
            }
            // The terrain can have come since the circuit was copied. The next pump finds that out.
            if (powers[wire] == WireCircuit.UNDECIDED || !isSurrounded) {
                powers[wire] = circuit.powerBefore(wire);
                this.awaitTerrain(position);
            }
        }
        return powers;
    }

    private void refuse(Sent stale) {
        for (long seed : stale.turn.circuit().seeds()) {
            this.note(seed, stale.refusals + 1);
        }
        this.take(stale);
        this.refused.increment();
    }

    private void captureNoted(long maxNanos) {
        long start = System.nanoTime();
        // By count, because the blocks around a wire can note more.
        for (int left = this.noted.size();
                left > 0 && !this.noted.isEmpty() && this.sent.size() < MAX_SENT; left--) {
            long wire = this.noted.next();
            int refusals = this.endNote(wire);
            BlockPos pos = BlockPos.of(wire);
            if (this.terrain.hasInputs(pos)) {
                this.update(pos, refusals);
            } else {
                this.awaitTerrain(wire);
            }
            if (System.nanoTime() - start >= maxNanos) {
                return;
            }
        }
    }

    /** Before a noted wire is looked at. Returns its refusals. */
    private int endNote(long wire) {
        if (this.sentWires.containsKey(wire)) {
            this.outdated.put(wire, this.lastNumber);
        }
        this.unfinished.remove(wire);
        return this.noted.remove(wire);
    }

    private void update(BlockPos pos, int refusals) {
        BlockState state = this.terrain.state(pos);
        if (!WireTerrain.isWire(state)
                || this.terrain.isSettled(pos, state.getValue(RedstoneWireBlock.POWER))) {
            return;
        }

        WireCircuit circuit = new CircuitCapture(this.terrain, this.host, this.noted::contains, this.maxWires)
                .capture(pos);
        int mostRefusals = refusals;
        for (long seed : circuit.seeds()) {
            // The first seed's note has ended already.
            if (this.noted.contains(seed)) {
                mostRefusals = Math.max(mostRefusals, this.endNote(seed));
            }
        }
        if (!this.send(circuit, mostRefusals)) {
            this.solvedByHost.increment();
            this.install(circuit, circuit.solve());
        }
    }

    /** Returns false if the server thread has to solve the circuit itself. */
    private boolean send(WireCircuit circuit, int refusals) {
        if (this.closing || refusals >= MAX_REFUSALS) {
            return false;
        }

        CircuitTurn turn = new CircuitTurn(circuit, this.lastNumber + 1, this.solved, this.solvedByTurns);
        int home = Math.floorMod(HashCommon.mix(circuit.positions()[0]), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            if (!this.warnedOfFullPool && !this.turns.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("Vanadium's workers are full. The server thread calculates the power of redstone itself");
            }
            return false;
        }
        this.lastNumber = turn.number();
        this.sent.put(turn.number(), new Sent(turn, handle, refusals));
        for (long wire : circuit.positions()) {
            this.sentWires.addTo(wire, 1);
        }
        for (long seed : circuit.seeds()) {
            this.unfinished.add(seed);
        }
        handle.signal();
        return true;
    }

    /** Adds the chunk's unfinished updates to the ticks that are about to be saved with it. */
    public void packNoted(ChunkPos pos, List<SavedTick<Block>> packed) {
        this.unfinished.pack(pos.pack(), packed);
    }

    /**
     * Notes the updates that were saved with a chunk, when it has just been read and nobody else has its ticks yet.
     * Also while the level closes, which finishes them as well.
     *
     * @return the ticks without them, for the chunk to use instead
     */
    public LevelChunkTicks<Block> resume(LevelChunkTicks<Block> ticks, long gameTime) {
        if (ticks.count() == 0) {
            return ticks;
        }

        List<SavedTick<Block>> others = ticks.pack(gameTime);
        for (SavedTick<Block> tick : others) {
            if (tick.type() == Blocks.REDSTONE_WIRE) {
                long wire = tick.pos().asLong();
                this.unfinished.noteSaved(wire);
                this.note(wire, 0);
            }
        }
        boolean hadWires = others.removeIf(tick -> tick.type() == Blocks.REDSTONE_WIRE);
        return hadWires ? new LevelChunkTicks<>(others) : ticks;
    }

    /**
     * When the level goes, before it is saved. Finishes every update on the server thread without waiting for a turn.
     * Wires that wait for terrain are left to Minecraft, which waits for it: nothing ticks any more that this could
     * hold up, and the save must not have power that is out of date. Dust is vanilla's afterwards. Calling it again
     * does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }

        this.closing = true;
        this.finishSent();
        for (int i = 0; i < MAX_CLOSING_ROUNDS && !this.noted.isEmpty(); i++) {
            this.captureNoted(Long.MAX_VALUE);
        }

        this.closed = true;
        // Chunks that this loads can have saved updates of their own.
        while (!this.isIdle()) {
            LongArrayList wires = this.unfinished.removeAll();
            this.noted.clear();
            this.waiting.clear();
            LOGGER.info("Minecraft finishes the power of {} redstone wires, for which it may have to load terrain",
                    wires.size());
            for (LongIterator left = wires.iterator(); left.hasNext(); ) {
                this.handedBack.increment();
                this.host.handBack(BlockPos.of(left.nextLong()));
            }
        }
        this.unfinished.outdateSaves(this.host);
    }

    private void finishSent() {
        while (!this.sent.isEmpty()) {
            Sent next = this.sent.removeFirst();
            if (!this.isCurrent(next)) {
                this.refuse(next);
                continue;
            }

            this.take(next);
            int @Nullable [] powers = next.turn.powers();
            if (powers != null) {
                this.installedFromTurns.increment();
            } else {
                this.solvedByHost.increment();
                powers = next.turn.circuit().solve();
            }
            this.install(next.turn.circuit(), powers);
        }
    }
}
