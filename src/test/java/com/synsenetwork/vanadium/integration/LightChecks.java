package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.BlockLightEngine;
import net.minecraft.world.level.lighting.BlockLightSectionStorage;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Light that other threads read while the light engine changes it. A sealed stone box high above the terrain gets a
 * glowstone that moves and is removed, then a hole in its lid that is closed again. Through each change four reader
 * threads read the block and sky light of every interior position, and each value must be the one from before or after
 * the change: the engine publishes a new section-map snapshot per batch while it keeps writing the next one, so a
 * reader must never see a half-written section or a later batch's value. The expected values are vanilla's propagation
 * rules: 15 minus the Manhattan distance to the glowstone, and 15 minus the horizontal distance to the sky column.
 */
final class LightChecks {
    private static final ChunkPos CHUNK = new ChunkPos(56, 56);

    /** Outer edge of the cube: a stone shell around a 7x7x7 interior, inside one section. */
    private static final int SIZE = 9;
    private static final int CENTRE = SIZE / 2;
    private static final int READERS = 4;
    private static final int SETTLE_TICKS = 100;
    private static final Duration WAIT_LIMIT = Duration.ofSeconds(10);

    /** Sections that wait for their light in {@link #run}, and how many of them leave again. */
    private static final int QUEUED = 5_000;
    private static final int LEAVING = 4_990;

    /** The light of every interior position, in their order. */
    private record Light(int[] block, int[] sky) {
    }

    /** A change of the box, and the light before and after it. */
    private record Transition(String name, Light before, Light after, Runnable change) {
    }

    /** Vanilla's block light with its queue of sections open to the checks. */
    private static final class Queue extends BlockLightSectionStorage {
        private final BlockLightEngine engine;

        Queue(LightChunkGetter source) {
            super(source);
            this.engine = new BlockLightEngine(source);
        }

        Long2ObjectMap<DataLayer> map() {
            return this.queuedSections;
        }

        void queue(long section, @Nullable DataLayer data) {
            this.queueSectionData(section, data);
        }

        void pass() {
            this.markNewInconsistencies(this.engine);
        }
    }

    /** Threads that read every position until stopped and record the first value that is neither before nor after. */
    private final class Readers {
        private final Transition transition;

        /** How often each reader has read every position. */
        private final AtomicIntegerArray passes = new AtomicIntegerArray(READERS);
        private final AtomicReference<@Nullable String> failure = new AtomicReference<>();
        private final AtomicLong reads = new AtomicLong();
        private final List<Thread> threads = new ArrayList<>();
        private volatile boolean isStopped;

        Readers(Transition transition) {
            this.transition = transition;
            for (int i = 0; i < READERS; i++) {
                int index = i;
                this.threads.add(Thread.ofPlatform().daemon().name("LightChecks-Reader-" + index)
                        .unstarted(() -> this.read(index)));
            }
        }

        /** Returns once every reader has read every position at least once, before the change is made. */
        void start() {
            for (Thread thread : this.threads) {
                thread.start();
            }
            this.awaitPasses(new int[READERS], "first pass");
        }

        /** The light has settled: waits for one more full pass per reader, then stops them and checks what they saw. */
        void finish() {
            String name = this.transition.name;
            int[] settled = new int[READERS];
            for (int i = 0; i < READERS; i++) {
                settled[i] = this.passes.get(i);
            }
            try {
                this.awaitPasses(settled, name + ": pass after settling");
            } finally {
                this.isStopped = true;
                for (Thread thread : this.threads) {
                    Threads.join(thread, WAIT_LIMIT);
                }
            }
            check(this.failure.get() == null, name + ": " + this.failure.get());
        }

        /** Waits until each reader has made more passes than it had. */
        private void awaitPasses(int[] before, String what) {
            long deadline = System.nanoTime() + WAIT_LIMIT.toNanos();
            try {
                for (int i = 0; i < READERS; i++) {
                    while (this.passes.get(i) <= before[i]) {
                        check(this.failure.get() == null, what + ": " + this.failure.get());
                        check(System.nanoTime() < deadline, what + ": reader " + i + " made no progress");
                        Thread.sleep(1);
                    }
                }
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        private void read(int index) {
            Light before = this.transition.before;
            Light after = this.transition.after;
            List<BlockPos> positions = LightChecks.this.interior;

            while (!this.isStopped) {
                for (int i = 0; i < positions.size(); i++) {
                    // Only one layer changes per transition; each is checked on its own, since the two reads can see
                    // different snapshots.
                    BlockPos pos = positions.get(i);
                    int block = LightChecks.this.level.getBrightness(LightLayer.BLOCK, pos);
                    int sky = LightChecks.this.level.getBrightness(LightLayer.SKY, pos);
                    if (block != before.block[i] && block != after.block[i]) {
                        this.failure.compareAndSet(null, "block light " + block + " at " + pos + ", expected "
                                + before.block[i] + " or " + after.block[i]);
                        return;
                    }
                    if (sky != before.sky[i] && sky != after.sky[i]) {
                        this.failure.compareAndSet(null, "sky light " + sky + " at " + pos + ", expected "
                                + before.sky[i] + " or " + after.sky[i]);
                        return;
                    }
                }

                this.reads.addAndGet(2L * positions.size());
                this.passes.incrementAndGet(index);
            }
        }
    }

    private final ServerLevel level;

    /** Box cells 3..11 in x, y and z of one section, so the light changes stay in one section of one chunk. */
    private final BlockPos origin;
    private final List<BlockPos> interior = new ArrayList<>();

    /** Of the transition that is under way. */
    private @Nullable Readers readers;
    private long reads;

    LightChecks(ServerLevel level) {
        this.level = level;
        this.origin = CHUNK.getBlockAt(3, Math.floorDiv(level.getMaxY() - 40, 16) * 16 + 3, 3);
        for (int x = 1; x < SIZE - 1; x++) {
            for (int y = 1; y < SIZE - 1; y++) {
                for (int z = 1; z < SIZE - 1; z++) {
                    this.interior.add(this.origin.offset(x, y, z));
                }
            }
        }
    }

    /** What waits for its light stays when the queue gets a new map, which it does once most of a lot has left it. */
    void run() {
        Queue queue = new Queue(this.level.getChunkSource());
        Long2ObjectMap<DataLayer> first = queue.map();
        long[] sections = new long[QUEUED];
        DataLayer[] layers = new DataLayer[QUEUED];
        for (int i = 0; i < QUEUED; i++) {
            sections[i] = SectionPos.asLong(i % 100 - 50, i % 24 - 4, i / 100);
            layers[i] = new DataLayer((int) sections[i] & 15);
            queue.queue(sections[i], layers[i]);
        }
        queue.pass();
        check(queue.map() == first, "a full queue got a new map");

        for (int i = 0; i < LEAVING; i++) {
            queue.queue(sections[i], null);
        }
        queue.queue(sections[LEAVING], layers[LEAVING]);
        queue.pass();
        Long2ObjectMap<DataLayer> second = queue.map();
        check(second != first, "a queue with 5000 used slots for 10 sections kept its map");
        check(second.size() == QUEUED - LEAVING, "sections were lost: " + second);
        for (int i = LEAVING; i < QUEUED; i++) {
            check(queue.getDataLayerData(sections[i]) == layers[i], "sections were lost: " + second);
        }

        queue.queue(sections[LEAVING], layers[LEAVING]);
        queue.pass();
        check(queue.map() == second, "a new map was replaced at once");
        System.out.println("LIGHT_QUEUE_CHECKS_PASSED");
    }

    void schedule(TickedChecks checks) {
        List<Transition> transitions = this.transitions();

        checks.then("light: force a chunk and seal a box", () -> {
            check(this.level.setChunkForced(CHUNK.x(), CHUNK.z(), true), "could not force light chunk");
            this.level.getChunk(CHUNK.x(), CHUNK.z());
            this.sealBox();
        });

        checks.await("light: sealed box goes dark", SETTLE_TICKS, () ->
                this.matches(transitions.getFirst().before));
        for (Transition transition : transitions) {
            checks.then("light: " + transition.name, () -> {
                this.readers = new Readers(transition);
                this.readers.start();
                transition.change.run();
            });

            checks.await("light: " + transition.name + " settles", SETTLE_TICKS, () ->
                    this.matches(transition.after));

            checks.then("light: " + transition.name + " read consistently", () -> {
                Readers finished = Objects.requireNonNull(this.readers);
                finished.finish();
                this.reads += finished.reads.get();
            });
        }

        checks.then("light: release the chunk", () -> {
            this.level.setChunkForced(CHUNK.x(), CHUNK.z(), false);
            System.out.println("LIGHT_CHECKS_PASSED transitions=" + transitions.size() + " positions="
                    + this.interior.size() + " reads=" + this.reads);
        });
    }

    private List<Transition> transitions() {
        BlockPos lamp = this.origin.offset(CENTRE, CENTRE, CENTRE);
        BlockPos moved = this.origin.offset(CENTRE + 2, CENTRE + 1, CENTRE - 2);
        BlockPos hole = this.origin.offset(CENTRE, SIZE - 1, CENTRE);
        int[] dark = new int[this.interior.size()];
        int[] glow = new int[dark.length];
        int[] glowMoved = new int[dark.length];
        int[] skyColumn = new int[dark.length];
        for (int i = 0; i < dark.length; i++) {
            BlockPos pos = this.interior.get(i);
            glow[i] = 15 - pos.distManhattan(lamp);
            glowMoved[i] = 15 - pos.distManhattan(moved);
            // Full sky light falls straight down the column under the hole, then loses one per sideways step.
            skyColumn[i] = 15 - Math.abs(pos.getX() - hole.getX()) - Math.abs(pos.getZ() - hole.getZ());
        }

        Light sealed = new Light(dark, dark);
        Light lit = new Light(glow, dark);
        Light litMoved = new Light(glowMoved, dark);
        Light open = new Light(dark, skyColumn);
        return List.of(
                new Transition("glowstone placed", sealed, lit, () -> this.set(lamp, Blocks.GLOWSTONE)),
                // One batch removes the old light, darkening cells that the new glowstone lights again: a snapshot that
                // a later write reached would show those cells dark, which is neither value.
                new Transition("glowstone moved", lit, litMoved, () -> {
                    this.set(lamp, Blocks.AIR);
                    this.set(moved, Blocks.GLOWSTONE);
                }),
                new Transition("glowstone removed", litMoved, sealed, () -> this.set(moved, Blocks.AIR)),
                new Transition("lid opened", sealed, open, () -> this.set(hole, Blocks.AIR)),
                new Transition("lid closed", open, sealed, () -> this.set(hole, Blocks.STONE)));
    }

    private void set(BlockPos pos, Block block) {
        this.level.setBlockAndUpdate(pos, block.defaultBlockState());
    }

    private void sealBox() {
        for (int x = 0; x < SIZE; x++) {
            for (int y = 0; y < SIZE; y++) {
                for (int z = 0; z < SIZE; z++) {
                    boolean isShell = x == 0 || y == 0 || z == 0 || x == SIZE - 1 || y == SIZE - 1 || z == SIZE - 1;
                    this.set(this.origin.offset(x, y, z), isShell ? Blocks.STONE : Blocks.AIR);
                }
            }
        }
    }

    private boolean matches(Light light) {
        for (int i = 0; i < this.interior.size(); i++) {
            BlockPos pos = this.interior.get(i);
            if (this.level.getBrightness(LightLayer.BLOCK, pos) != light.block[i]
                    || this.level.getBrightness(LightLayer.SKY, pos) != light.sky[i]) {
                return false;
            }
        }
        return true;
    }
}
