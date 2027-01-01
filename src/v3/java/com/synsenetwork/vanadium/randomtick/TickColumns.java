package com.synsenetwork.vanadium.randomtick;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The chunks of one level that get random ticks, each with a {@link DrawTurn} of its own now and then, which draws its
 * ticks for some time ahead. In each game tick the host only goes to the blocks that were drawn for it, and asks the
 * live chunk again. It copies a section for the workers if that has blocks with random ticks and was changed since.
 *
 * <p>No chunk waits for another. One whose draw takes long, or that the host doesn't get to, catches up on
 * {@value #MAX_OWED} game ticks at most and does without the others. The chunks that are due take turns on the host.
 * One that stops ticking gives up its place among those that wait for a draw, and its finished draw makes room when
 * others need it.
 * What is drawn belongs to no save: it is forgotten if the chunk goes or stops ticking, or if the game rule changes.
 *
 * <p>Host. Knows the chunks only as objects, so that tests need no level.
 *
 * @param <C> a chunk, by identity
 */
final class TickColumns<C> implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Game ticks that a chunk can catch up on. Chosen, not measured. */
    static final int MAX_OWED = 20;

    /** The next ticks are drawn once this few are left. Chosen, not measured. */
    static final int LEAD_TICKS = 20;

    /** A chunk that hasn't ticked for so long is forgotten, give or take as much. In game ticks. */
    static final int MAX_IDLE_TICKS = 40;

    /** Draws at a time, of the pool's owners that all levels share. Chosen, not measured. */
    static final int MAX_DRAWS = 4096;

    /** Draws that the host looks at in one game tick to make room for others. Chosen, not measured. */
    static final int MAX_DRAW_CHECKS = 256;

    /** Blocks that one chunk ticks before it is the next one's turn. Chosen, not measured. */
    static final int SLICE = 16;

    /** After this much time in a game tick no other block is ticked, and no other chunk sent. Chosen, not measured. */
    static final long RUN_NANOS = TimeUnit.MILLISECONDS.toNanos(4);
    static final long SEND_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private static final class Column<C> {
        private final C chunk;
        private final int chunkX;
        private final int chunkZ;

        /** By section index: what the last draw has found, and the edits of each section when it was last copied. */
        private @Nullable TickingSpots[] spots;
        private final int[] copiedEdits;

        /** The last game tick in which the level has ticked the chunk. */
        private long lastTick;

        /** Game ticks that have passed for the chunk and aren't due yet, because they aren't drawn. */
        private int owed;

        /** Both are there from the request of a draw until its answer. */
        private @Nullable DrawTurn turn;
        private @Nullable TurnHandle handle;

        private @Nullable DrawnTicks current;
        private @Nullable DrawnTicks next;

        /** In {@link #current}: how many of its game ticks are due, and the first hit that wasn't run. */
        private int dueTicks;
        private int nextHit;

        private boolean isForgotten;

        private Column(C chunk, int chunkX, int chunkZ, int sections) {
            this.chunk = chunk;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.spots = new TickingSpots[sections];
            this.copiedEdits = new int[sections];
        }

        private boolean isDue() {
            return this.current != null && this.dueTicks > 0 && this.nextHit < this.current.end(this.dueTicks - 1);
        }

        private int ticksLeft() {
            return this.current == null ? 0 : this.current.ticks() - this.dueTicks;
        }

        /** Makes the game ticks due that are owed, as far as they are drawn. */
        private void advance() {
            while (this.owed > 0) {
                if (this.ticksLeft() == 0) {
                    if (this.next == null || this.isDue()) {
                        return;
                    }
                    this.current = this.next;
                    this.next = null;
                    this.dueTicks = 0;
                    this.nextHit = 0;
                }
                this.dueTicks++;
                this.owed--;
            }
        }

        /** A draw that is under way goes on, because its copies are still good. */
        private void dropTicks() {
            this.current = null;
            this.next = null;
            this.dueTicks = 0;
            this.nextHit = 0;
            this.owed = 0;
        }
    }

    private final TickHost<C> host;
    private final TickingBlocks blocks;
    private final TurnPool pool;
    private final LongSupplier nanoTime;

    /** By packed position. */
    private final Long2ObjectOpenHashMap<Column<C>> columns = new Long2ObjectOpenHashMap<>();

    /** Those with hits that are due, and those that need a draw. Each in the order in which they came. */
    private final ReferenceLinkedOpenHashSet<Column<C>> due = new ReferenceLinkedOpenHashSet<>();
    private final ReferenceLinkedOpenHashSet<Column<C>> waiting = new ReferenceLinkedOpenHashSet<>();

    /** Those with a draw whose answer the host hasn't taken yet, in the order in which it looks for room. */
    private final ReferenceLinkedOpenHashSet<Column<C>> drawing = new ReferenceLinkedOpenHashSet<>();

    private DrawGate gate = DrawGate.OPEN;

    /** The game rule's value in this game tick. 0 if nothing ticks. */
    private int speed;
    private long tick;
    private long ticked;
    private long missed;
    private boolean warnedOfFullPool;
    private boolean warnedOfSpeed;

    /** @param nanoTime {@link System#nanoTime}, or a test's own clock */
    TickColumns(TickHost<C> host, TickingBlocks blocks, TurnPool pool, LongSupplier nanoTime) {
        this.host = host;
        this.blocks = blocks;
        this.pool = pool;
        this.nanoTime = nanoTime;
    }

    /** All chunks whose ticks are drawn from now on pass this gate. */
    void setGate(DrawGate gate) {
        this.gate = gate;
    }

    RandomTickProgress progress() {
        return new RandomTickProgress(this.columns.size(), this.drawing.size(), this.due.size(), this.ticked,
                this.missed);
    }

    /** @param chunk packed position */
    boolean contains(long chunk) {
        return this.columns.containsKey(chunk);
    }

    /** @param speed the game rule's value. If it has changed, nothing that was drawn before counts any more */
    void beginTick(int speed) {
        if (speed == this.speed) {
            return;
        }

        this.speed = speed;
        if (speed == 0) {
            this.forgetAll();
            return;
        }
        this.due.clear();
        for (Column<C> column : this.columns.values()) {
            column.dropTicks();
        }
    }

    /** For each chunk that gets random ticks in this game tick. Runs no block, so the caller can go through a map. */
    void visit(C chunk, int chunkX, int chunkZ) {
        if (this.speed == 0) {
            return;
        }

        Column<C> column = this.column(chunk, chunkX, chunkZ);
        column.lastTick = this.tick;
        this.collect(column);
        if (column.owed < MAX_OWED) {
            column.owed++;
        } else {
            this.missed++;
        }
        column.advance();

        if (column.isDue()) {
            this.due.add(column);
        }
        if (column.turn == null && column.next == null && column.ticksLeft() <= LEAD_TICKS) {
            this.waiting.add(column);
        }
    }

    /** Ticks the blocks that are due, and has workers draw what comes after them. */
    void endTick() {
        this.runDue();
        this.sendWaiting();
        if (this.tick % MAX_IDLE_TICKS == 0) {
            this.forgetIdle();
        }
        this.tick++;
    }

    private Column<C> column(C chunk, int chunkX, int chunkZ) {
        long position = ChunkPos.pack(chunkX, chunkZ);
        Column<C> column = this.columns.get(position);
        if (column != null && column.chunk == chunk) {
            return column;
        }

        if (column != null) {
            this.forget(column);
        }
        Column<C> created = new Column<>(chunk, chunkX, chunkZ, this.host.sectionCount(chunk));
        this.columns.put(position, created);
        return created;
    }

    private void collect(Column<C> column) {
        DrawnTicks drawn = column.turn == null ? null : column.turn.drawn();
        if (drawn == null) {
            return;
        }

        column.turn = null;
        column.handle = null;
        this.drawing.remove(column);
        column.spots = drawn.spots();
        if (drawn.speed() != this.speed) {
            return;
        }
        column.next = drawn;
        if (drawn.isThinned() && !this.warnedOfSpeed) {
            this.warnedOfSpeed = true;
            LOGGER.warn("The game rule random_tick_speed is {}. In some chunks that is more than Vanadium runs, which "
                    + "is about {} random ticks per chunk and game tick", this.speed, TickDraw.HITS_PER_TICK);
        }
    }

    private void runDue() {
        long start = this.nanoTime.getAsLong();
        while (!this.due.isEmpty()) {
            Column<C> column = this.due.removeFirst();
            // One that the level didn't tick this time comes back with its next game tick.
            if (column.lastTick != this.tick) {
                continue;
            }

            boolean hasTime = this.runSlice(column, start);
            if (!column.isForgotten && column.isDue() && this.host.isTicking(column.chunk)) {
                this.due.add(column);
            }
            if (!hasTime) {
                return;
            }
        }
    }

    /** Returns false once the time is over. A single block can take longer, as nobody can interrupt it. */
    private boolean runSlice(Column<C> column, long start) {
        for (int i = 0; i < SLICE; i++) {
            // Asked each time: what a block does can load chunks, and with that let this one go.
            if (column.isForgotten || !column.isDue() || !this.host.isTicking(column.chunk)) {
                return true;
            }

            int hit = column.current.hit(column.nextHit++);
            this.ticked++;
            if (DrawnTicks.isPrecipitation(hit)) {
                this.host.tickPrecipitation(column.chunk, DrawnTicks.columnOf(hit));
            } else {
                this.host.tickBlock(column.chunk, DrawnTicks.sectionOf(hit), DrawnTicks.positionOf(hit));
            }
            if (this.nanoTime.getAsLong() - start >= RUN_NANOS) {
                return false;
            }
        }
        return true;
    }

    private void sendWaiting() {
        long start = this.nanoTime.getAsLong();
        this.makeRoom();
        while (!this.waiting.isEmpty()) {
            Column<C> column = this.waiting.first();
            // One that the level didn't tick this time asks again with its next game tick.
            if (column.lastTick == this.tick && (this.drawing.size() >= MAX_DRAWS || !this.send(column))) {
                return;
            }
            this.waiting.removeFirst();
            if (this.nanoTime.getAsLong() - start >= SEND_NANOS) {
                return;
            }
        }
    }

    /**
     * Takes the answers of chunks that may not tick any more, if those that wait don't all have room. The others' are
     * taken when they tick.
     */
    private void makeRoom() {
        int checks = Math.min(MAX_DRAW_CHECKS, this.drawing.size());
        for (int i = 0; i < checks && this.drawing.size() + this.waiting.size() > MAX_DRAWS; i++) {
            Column<C> column = this.drawing.first();
            this.collect(column);
            if (column.turn != null) {
                // Draws that take long must not hide the finished ones behind them.
                this.drawing.addAndMoveToLast(column);
            }
        }
    }

    /** Returns false if the pool has no room. Then the chunk waits on. */
    private boolean send(Column<C> column) {
        @Nullable TickingSpots[] spots = column.spots.clone();
        @Nullable PackedSection[] copies = new PackedSection[spots.length];
        int[] edits = column.copiedEdits.clone();
        for (int i = 0; i < spots.length; i++) {
            if (!this.host.hasTicking(column.chunk, i)) {
                spots[i] = TickingSpots.NONE;
                continue;
            }

            int current = this.host.edits(column.chunk, i);
            // One that had nothing to tick wasn't copied, so its edits say nothing.
            if (spots[i] == null || spots[i] == TickingSpots.NONE || edits[i] != current) {
                spots[i] = null;
                copies[i] = this.host.copy(column.chunk, i);
                edits[i] = current;
            }
        }

        DrawTurn turn = new DrawTurn(column.chunkX, column.chunkZ, this.blocks, this.gate, this.speed,
                this.host.nextSeed(), spots, copies);
        int home = Math.floorMod(HashCommon.mix(ChunkPos.pack(column.chunkX, column.chunkZ)),
                this.pool.workerCount());
        // Not BACKGROUND: generation may take all of those workers for longer.
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("Vanadium's workers are full. In some chunks crops and other blocks with random ticks "
                        + "wait for room");
            }
            return false;
        }

        System.arraycopy(edits, 0, column.copiedEdits, 0, edits.length);
        column.turn = turn;
        column.handle = handle;
        this.drawing.add(column);
        handle.signal();
        return true;
    }

    private void forgetIdle() {
        ObjectIterator<Column<C>> present = this.columns.values().iterator();
        while (present.hasNext()) {
            Column<C> column = present.next();
            if (this.tick - column.lastTick >= MAX_IDLE_TICKS) {
                this.release(column);
                present.remove();
            }
        }
    }

    /** When a chunk goes. Does nothing if another one is at its position by now. */
    void unload(C chunk, int chunkX, int chunkZ) {
        Column<C> column = this.columns.get(ChunkPos.pack(chunkX, chunkZ));
        if (column != null && column.chunk == chunk) {
            this.forget(column);
        }
    }

    private void forget(Column<C> column) {
        this.columns.remove(ChunkPos.pack(column.chunkX, column.chunkZ));
        this.release(column);
    }

    /** A turn that runs goes on, but nobody looks at its answer. */
    private void release(Column<C> column) {
        column.isForgotten = true;
        this.due.remove(column);
        this.waiting.remove(column);
        if (column.handle != null) {
            column.handle.retire();
            this.drawing.remove(column);
        }
    }

    private void forgetAll() {
        this.due.clear();
        this.waiting.clear();
        this.drawing.clear();
        this.columns.values().forEach(this::release);
        this.columns.clear();
    }

    /** Forgets all chunks without waiting for a turn. Calling it again does nothing. */
    @Override
    public void close() {
        this.speed = 0;
        this.forgetAll();
    }
}
