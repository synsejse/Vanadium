package com.synsenetwork.vanadium.light;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Computes the light of one level in turns where a block changes for it: a lantern or a lamp that is switched, which
 * only changes the light of blocks, and a wall, a roof or a hole in them, which changes that of the sky as well.
 * Minecraft's engine keeps, saves and sends the light from here. It computes all other light itself: that of new
 * chunks, of changes near chunks that aren't loaded, of a section's first block and its last, and of very many changes
 * at once.
 *
 * <p>Three threads have their part in it:
 * <ol>
 * <li>The server thread {@linkplain #take takes} a change, so that Minecraft's engine doesn't hear of it. In
 * {@link #pump} it copies the blocks around it into a {@link LightJob}.
 * <li>Workers solve the sections of the job from these copies alone, each for one of the two kinds of light.
 * <li>The light thread {@linkplain #settle settles} it between two of Minecraft's batches, and the next one publishes
 * the light of all its sections at once, that of blocks and of the sky.
 * </ol>
 *
 * <p>Minecraft's engine goes on from the light that it has, so solved light may only replace it if both are about the
 * same blocks. A job begins when the engine has nothing to do around it, and counts only if the engine has been given
 * nothing there since. Otherwise its blocks are given back: the engine then checks them as if it had just heard of
 * them. A change near a job that hasn't finished waits for it, and is solved with all that come meanwhile.
 *
 * <p>Never waits for a worker or the light thread. One per level, which closes it after the last turn.
 */
public final class LightTurns implements AutoCloseable {
    /** How many sections of a level are solved at a time. Chosen, not measured. */
    private static final int MAX_LANES = 4;

    /** Enough to keep the lanes busy. Later changes wait together, which saves more than an earlier copy. */
    private static final int MAX_JOBS = 32;

    /**
     * One lantern has 7 to 20, a wall twice as many, and a hole in a roof also those down to the ground. With more the
     * copies and the wait get long, and Minecraft's engine gets the blocks.
     */
    private static final int MAX_TILES = 128;

    /** Of one job. The host looks at each of them, which Minecraft's engine does on its own thread. Not measured. */
    private static final int MAX_BLOCKS = 1024;

    /** After this much time a pump ends with the section it copies. */
    private static final long PUMP_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /**
     * How far the sky shines down around a change, before Minecraft's engine is to check the block.
     *
     * @param column null if that is as before
     */
    private record SkyNote(long block, @Nullable LightChange column) {
    }

    /** An owner that solves one section in each of its turns. */
    private final class Lane implements Turn {
        private final TurnHandle handle;

        private Lane(TurnPool pool, int home) {
            TurnHandle admitted = pool.admit(TurnPriority.ORDINARY, home, this);
            if (admitted == null) {
                throw new IllegalStateException("the pool has no place for the light of a level");
            }
            this.handle = admitted;
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            LightJob job = LightTurns.this.waiting.peek();
            if (job == null) {
                return;
            }

            int tile = job.takeTile();
            if (tile < 0) {
                LightTurns.this.waiting.remove(job);
            } else {
                boolean ended = job.solve(tile, LightTurns.this.solvers.of(worker));
                LightTurns.this.solved.increment();
                if (job.isSky(tile)) {
                    LightTurns.this.solvedSky.increment();
                }
                if (ended) {
                    LightTurns.this.ended.add(job);
                }
            }
            handle.signal();
        }

        @Override
        public String toString() {
            return "the light of a level";
        }
    }

    private final Thread host;
    private final LightEngineAccess engine;
    private final VanillaLightWork work;
    private final LightInputs inputs;
    private final LightSolvers solvers;

    /** The lowest and the highest section with light, one below and one above the level's own. */
    private final int minSectionY;
    private final int maxSectionY;

    private final List<Lane> lanes = new ArrayList<>();

    /** What the lanes work on, the first one first. */
    private final Queue<LightJob> waiting = new ConcurrentLinkedQueue<>();

    /** Solved or given back, for the light thread. One that {@link #awaitSections waits} isn't in here meanwhile. */
    private final Queue<LightJob> ended = new ConcurrentLinkedQueue<>();

    /** In the light thread's current batch, and its own. */
    private final List<LightJob> settling = new ArrayList<>();

    /** The next five are the host's. */
    private final LightEdits edits = new LightEdits();

    /** Those that haven't finished. */
    private final List<LightJob> jobs = new ArrayList<>();

    /** Whether nothing can begin before a job has finished or a block changes. Spares most pumps the search. */
    private boolean waitsForJobs;

    /** From {@link #noteSky} until the {@link #take} that follows. */
    private @Nullable SkyNote skyNote;
    private boolean closed;

    private final LongAdder taken = new LongAdder();
    private final LongAdder solved = new LongAdder();
    private final LongAdder solvedSky = new LongAdder();
    private final LongAdder installed = new LongAdder();
    private final LongAdder givenBack = new LongAdder();

    /** On the host. */
    LightTurns(TurnPool pool, LightSolvers solvers, LightEngineAccess engine, LightInputs inputs, int minSectionY,
            int maxSectionY) {
        this.host = Thread.currentThread();
        this.engine = engine;
        this.work = engine.vanadium$work();
        this.inputs = inputs;
        this.solvers = solvers;
        this.minSectionY = minSectionY;
        this.maxSectionY = maxSectionY;

        int laneCount = Math.min(MAX_LANES, pool.workerCount());
        for (int i = 0; i < laneCount; i++) {
            this.lanes.add(new Lane(pool, i * pool.workerCount() / laneCount));
        }
    }

    /** Server thread, when the level has loaded. Its light engine hands on changes of blocks from now on. */
    public static LightTurns start(TurnPool pool, LightSolvers solvers, ServerLevel level) {
        LightEngineAccess engine = (LightEngineAccess) level.getChunkSource().getLightEngine();
        LightTurns turns = new LightTurns(pool, solvers, engine, new LoadedLightInputs(level, solvers.materials()),
                level.getMinSectionY() - 1, level.getMaxSectionY() + 1);
        engine.vanadium$setLightTurns(turns);
        return turns;
    }

    /**
     * Right before the {@link #take} of the same change, as Minecraft finds out how far down the sky shines since then.
     * Any thread, but only the host's changes are taken.
     *
     * @param lowestBefore the y of the column's lowest source before the change, as Minecraft has it
     * @param lowestAfter  the same after it
     */
    public void noteSky(BlockPos pos, int lowestBefore, int lowestAfter) {
        if (Thread.currentThread() != this.host) {
            return;
        }

        LightChange column = null;
        if (lowestBefore != lowestAfter) {
            // Minecraft's lowest y of all stands for a column without an end.
            int bottom = SectionPos.sectionToBlockCoord(this.minSectionY);
            column = new LightChange(pos.getX(), pos.getZ(), Math.max(Math.min(lowestBefore, lowestAfter), bottom),
                    Math.max(lowestBefore, lowestAfter));
        }
        this.skyNote = new SkyNote(pos.asLong(), column);
    }

    /**
     * In place of Minecraft's check of a block that has changed for the light. Returns false if Minecraft has to do it.
     * Any thread, but only the host's changes are taken. One that lets light through differently needs
     * {@link #noteSky} before.
     */
    public boolean take(BlockPos pos, BlockState before, BlockState after) {
        if (Thread.currentThread() != this.host) {
            return false;
        }
        SkyNote note = this.skyNote;
        this.skyNote = null;
        if (this.closed) {
            return false;
        }

        if (isSameToPassingLight(before, after)) {
            this.edits.add(pos);
        } else if (note == null || note.block() != pos.asLong()) {
            return false;
        } else if (this.inputs.hasSky()) {
            this.edits.addBarrier(pos, note.column());
        } else {
            this.edits.add(pos);
        }
        this.waitsForJobs = false;
        this.taken.increment();
        return true;
    }

    /** Whether all light gets past both alike, that of the sky included. They can still shine differently. */
    private static boolean isSameToPassingLight(BlockState before, BlockState after) {
        return before.getLightDampening() == after.getLightDampening()
                && !before.useShapeForLightOcclusion() && !after.useShapeForLightOcclusion();
    }

    /**
     * Host, whenever Minecraft looks for work for its light thread, which is mostly between ticks. So all changes of a
     * tick are solved together.
     */
    public void pump() {
        if (this.jobs.isEmpty() && this.edits.isEmpty()) {
            return;
        }

        if (this.jobs.removeIf(LightJob::isFinished)) {
            this.waitsForJobs = false;
        }
        for (LightJob job : this.jobs) {
            // The light thread would find that out as well, but only after all of the job has been solved.
            if (!job.hasEnded() && job.isDisturbed(this.work)) {
                this.giveBack(job);
            }
        }
        if (!this.edits.isEmpty() && !this.waitsForJobs) {
            this.beginJobs();
        }
    }

    private void beginJobs() {
        long deadline = System.nanoTime() + PUMP_NANOS;
        for (LightCluster cluster : this.edits.clusters()) {
            if (this.jobs.size() >= MAX_JOBS) {
                break;
            }
            if (this.isNearJob(cluster)) {
                continue;
            }
            if (!this.begin(cluster, deadline)) {
                return;
            }
        }
        this.waitsForJobs = true;
    }

    private boolean isNearJob(LightCluster cluster) {
        for (LightJob job : this.jobs) {
            for (long chunk : cluster.chunks()) {
                if (job.isNear(chunk)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns false if the time was over while it copied blocks. The copies are kept, and the next call goes on. */
    private boolean begin(LightCluster cluster, long deadline) {
        long[] near = cluster.near().toLongArray();
        int completed = this.work.completed(near);
        int submitted = this.work.submitted(near);
        if (completed != submitted || cluster.blocks().length > MAX_BLOCKS || !this.inputs.areLit(cluster.near())) {
            this.giveBack(cluster);
            return true;
        }

        LongSet blockTiles = this.tiles(cluster.blocks());
        LongSet skyTiles = this.tiles(cluster.barriers());
        for (LightChange column : cluster.columns()) {
            column.addAffected(skyTiles, this.minSectionY, this.maxSectionY);
        }
        if (blockTiles.size() + skyTiles.size() > MAX_TILES) {
            this.giveBack(cluster);
            return true;
        }

        LongSet tiles = new LongOpenHashSet(blockTiles);
        tiles.addAll(skyTiles);
        Long2ObjectOpenHashMap<LightSection> copies = new Long2ObjectOpenHashMap<>();
        for (long tile : tiles) {
            for (int i = 0; i < 27; i++) {
                int x = SectionPos.x(tile) + i % 3 - 1;
                int y = SectionPos.y(tile) + i / 9 - 1;
                int z = SectionPos.z(tile) + i / 3 % 3 - 1;
                long position = SectionPos.asLong(x, y, z);
                if (copies.containsKey(position)) {
                    continue;
                }

                LightSection section = this.inputs.known(x, y, z);
                if (section == null) {
                    section = this.inputs.copy(x, y, z);
                    // Only after a copy, so that each call gets further, however late it was when it began.
                    if (System.nanoTime() - deadline >= 0) {
                        return false;
                    }
                }
                copies.put(position, section);
            }
        }

        Long2ObjectOpenHashMap<SkySources> skies = new Long2ObjectOpenHashMap<>();
        for (long tile : skyTiles) {
            for (int i = 0; i < 9; i++) {
                int x = SectionPos.x(tile) + i % 3 - 1;
                int z = SectionPos.z(tile) + i / 3 - 1;
                long chunk = ChunkPos.pack(x, z);
                if (!skies.containsKey(chunk)) {
                    skies.put(chunk, this.inputs.sky(x, z));
                }
            }
        }

        LightJob job = new LightJob(cluster, submitted, blockTiles, skyTiles, copies, skies);
        this.edits.remove(cluster);
        this.jobs.add(job);
        this.waiting.add(job);
        for (Lane lane : this.lanes) {
            lane.handle.signal();
        }
        return true;
    }

    /** All sections that light from or through these blocks can reach. */
    private LongSet tiles(long[] blocks) {
        LongSet tiles = new LongOpenHashSet();
        for (long block : blocks) {
            int y = BlockPos.getY(block);
            new LightChange(BlockPos.getX(block), BlockPos.getZ(block), y, y)
                    .addAffected(tiles, this.minSectionY, this.maxSectionY);
        }
        return tiles;
    }

    private void giveBack(LightJob job) {
        if (job.giveBack()) {
            this.ended.add(job);
        }
    }

    private void giveBack(LightCluster cluster) {
        LightJob job = LightJob.givenBack(cluster);
        this.edits.remove(cluster);
        this.jobs.add(job);
        this.ended.add(job);
    }

    /**
     * Host, before Minecraft saves a chunk for the last time and drops its light. Changes near it that nobody has begun
     * with go back to Minecraft while it still has the chunk.
     *
     * @param chunk its packed position
     * @return what the save has to come after, or null if nothing near the chunk is left to do
     */
    public @Nullable CompletableFuture<?> beforeUnload(long chunk) {
        LightCluster cluster = this.edits.near(chunk);
        if (cluster != null) {
            this.giveBack(cluster);
            this.engine.vanadium$scheduleUpdate();
        }

        CompletableFuture<?> unfinished = null;
        for (LightJob job : this.jobs) {
            if (job.isNear(chunk) && !job.isFinished()) {
                unfinished = unfinished == null
                        ? job.finished()
                        : CompletableFuture.allOf(unfinished, job.finished());
            }
        }
        return unfinished;
    }

    /** Any thread. Whether the light thread has something to {@link #settle}. */
    public boolean hasEndedJobs() {
        return !this.ended.isEmpty();
    }

    /**
     * Light thread, before a batch. Gives Minecraft's engine the light of each solved job, or its blocks if the engine
     * has been given something near it meanwhile.
     */
    public void settle() {
        LightJob job;
        while ((job = this.ended.poll()) != null) {
            int blocks = job.cluster().blocks().length;
            if (job.isSolved() && !job.isDisturbed(this.work)) {
                this.install(job);
                this.installed.add(blocks);
            } else if (!job.canCheck()) {
                this.awaitSections(job);
                continue;
            } else {
                for (long block : job.cluster().blocks()) {
                    this.engine.vanadium$checkBlock(block);
                }
                // So that a job near it that began before doesn't undo what the engine does now.
                for (long chunk : job.cluster().chunks()) {
                    this.work.addChecked(chunk);
                }
                this.givenBack.add(blocks);
            }
            this.settling.add(job);
        }
    }

    /**
     * Brings the job back once Minecraft's engine knows which sections of its chunks are empty. Each chunk has an
     * action of its own in Minecraft's queue, because the engine gets the tasks of different chunks in any order.
     */
    private void awaitSections(LightJob job) {
        Runnable caughtUp = () -> {
            if (job.catchUp()) {
                this.ended.add(job);
            }
        };
        for (long chunk : job.cluster().chunks()) {
            this.engine.vanadium$afterSectionChanges(chunk, caughtUp);
        }
    }

    private void install(LightJob job) {
        long[] tiles = job.tiles();
        for (int i = 0; i < tiles.length; i++) {
            LightLayer layer = job.isSky(i) ? LightLayer.SKY : LightLayer.BLOCK;
            DataLayer present = this.engine.vanadium$light(layer, tiles[i]);
            SectionLight light = job.light(i);
            // Where Minecraft stores none there is a section of air between that and any block. No light of blocks gets
            // there, and that of the sky is the same as at the bottom of the next section above that has some.
            if (present == null || isSame(present, light)) {
                continue;
            }

            DataLayer solved = light.toDataLayer();
            if (layer == LightLayer.SKY) {
                // Without an array a dark layer isn't saved, and Minecraft may load the light from above it instead.
                solved.getData();
            }
            this.engine.vanadium$setLight(layer, tiles[i], solved);
        }
    }

    private static boolean isSame(DataLayer present, SectionLight light) {
        for (int y = 0; y < SectionPos.SECTION_SIZE; y++) {
            for (int z = 0; z < SectionPos.SECTION_SIZE; z++) {
                for (int x = 0; x < SectionPos.SECTION_SIZE; x++) {
                    if (present.get(x, y, z) != light.level(x, y, z)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Light thread, after the batch has published its light. */
    public void finishSettled() {
        for (LightJob job : this.settling) {
            job.finish();
        }
        this.settling.clear();
    }

    /** Host. Whether all that was taken is settled, as far as the latest pump knew. For tests. */
    public boolean isIdle() {
        return this.edits.isEmpty() && this.jobs.isEmpty();
    }

    /** Any thread. */
    public LightProgress progress() {
        return new LightProgress(this.taken.sum(), this.solved.sum(), this.solvedSky.sum(), this.installed.sum(),
                this.givenBack.sum());
    }

    /**
     * Host, after the level's last turn or while others go on. Takes no more changes and gives Minecraft's engine all
     * that isn't solved. What is solved still counts. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;

        for (Lane lane : this.lanes) {
            lane.handle.retire();
        }
        for (LightJob job : this.jobs) {
            this.giveBack(job);
        }
        for (LightCluster cluster : this.edits.clusters()) {
            this.giveBack(cluster);
        }
        // At once, because Minecraft can unload the chunks next.
        this.engine.vanadium$scheduleUpdate();
    }
}
