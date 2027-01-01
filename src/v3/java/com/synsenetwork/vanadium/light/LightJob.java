package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The light around one {@link LightCluster}, as of the moment when the host copied its inputs. Workers solve its tiles,
 * the sections that its light can reach, each on its own. It ends once: all tiles are solved, or the host gives its
 * blocks back to Minecraft. Then the light thread settles and finishes it.
 */
final class LightJob implements LightView {
    private enum End {
        SOLVED,
        GIVEN_BACK
    }

    private final LightCluster cluster;

    /** The chunks near the cluster. */
    private final long[] near;

    /** What {@link VanillaLightWork#submitted} said of these when the inputs were copied. */
    private final int workBefore;

    /**
     * Packed sections, and the light of those that are solved. Each place belongs to who took the tile. First those for
     * the light of blocks, then those for the light of the sky.
     */
    private final long[] tiles;
    private final int blockTiles;
    private final @Nullable SectionLight[] light;

    /** By packed section: the tiles and all around them. Nobody changes it any more. */
    private final Long2ObjectOpenHashMap<LightSection> inputs;

    /** By packed chunk: those around the tiles for the light of the sky. Nobody changes it any more. */
    private final Long2ObjectOpenHashMap<SkySources> skies;

    private final AtomicInteger nextTile = new AtomicInteger();
    private final AtomicInteger unsolved;

    /** Null until it has ended. */
    private final AtomicReference<@Nullable End> end = new AtomicReference<>();

    private final CompletableFuture<@Nullable Void> finished = new CompletableFuture<>();

    /** Light thread: how many of the cluster's chunks {@link #catchUp} has not been called for. */
    private int chunksBehind;

    LightJob(LightCluster cluster, int workBefore, LongSet blockTiles, LongSet skyTiles,
            Long2ObjectOpenHashMap<LightSection> inputs, Long2ObjectOpenHashMap<SkySources> skies) {
        this.cluster = cluster;
        this.near = cluster.near().toLongArray();
        this.workBefore = workBefore;
        this.blockTiles = blockTiles.size();
        this.tiles = Arrays.copyOf(blockTiles.toLongArray(), this.blockTiles + skyTiles.size());
        System.arraycopy(skyTiles.toLongArray(), 0, this.tiles, this.blockTiles, skyTiles.size());
        this.light = new SectionLight[this.tiles.length];
        this.inputs = inputs;
        this.skies = skies;
        this.unsolved = new AtomicInteger(this.tiles.length);
        this.chunksBehind = cluster.chunks().size();
    }

    /** One that is Minecraft's from the start. */
    static LightJob givenBack(LightCluster cluster) {
        LightJob job = new LightJob(cluster, 0, LongSets.EMPTY_SET, LongSets.EMPTY_SET,
                new Long2ObjectOpenHashMap<>(), new Long2ObjectOpenHashMap<>());
        job.giveBack();
        return job;
    }

    LightCluster cluster() {
        return this.cluster;
    }

    /** Whether Minecraft's engine has been given anything near it since. Then the light of both wouldn't fit. */
    boolean isDisturbed(VanillaLightWork work) {
        return work.submitted(this.near) != this.workBefore;
    }

    /**
     * Light thread, before Minecraft's engine is made to check the blocks. False while it might not know yet that a
     * section of theirs isn't empty any more: light can't get to where the engine stores none.
     */
    boolean canCheck() {
        return this.chunksBehind == 0;
    }

    /**
     * Light thread, once for each of the cluster's chunks, when the next batch has all the changes of empty sections
     * there that came before the job ended. Returns whether that was the last chunk.
     */
    boolean catchUp() {
        this.chunksBehind--;
        return this.chunksBehind == 0;
    }

    /** Whether the light that it can change, or depends on, is in the chunk. */
    boolean isNear(long chunk) {
        return this.cluster.near().contains(chunk);
    }

    /** A worker's next tile, or -1 if all are taken or the job has ended. */
    int takeTile() {
        if (this.hasEnded()) {
            return -1;
        }
        int tile = this.nextTile.getAndIncrement();
        return tile < this.tiles.length ? tile : -1;
    }

    /**
     * For the worker that took the tile. Returns whether that was the last one and the job has ended with it.
     */
    boolean solve(int tile, LightSolver solver) {
        int x = SectionPos.x(this.tiles[tile]);
        int y = SectionPos.y(this.tiles[tile]);
        int z = SectionPos.z(this.tiles[tile]);
        SectionLight solved = this.isSky(tile) ? solver.solveSky(this, x, y, z) : solver.solveBlock(this, x, y, z);
        this.light[tile] = Objects.requireNonNull(solved, "an input of the light was not copied");
        // Also hands what this worker has written to who settles the job.
        return this.unsolved.decrementAndGet() == 0 && this.end.compareAndSet(null, End.SOLVED);
    }

    /** Returns whether the job has ended with it. */
    boolean giveBack() {
        return this.end.compareAndSet(null, End.GIVEN_BACK);
    }

    boolean hasEnded() {
        return this.end.get() != null;
    }

    boolean isSolved() {
        return this.end.get() == End.SOLVED;
    }

    long[] tiles() {
        return this.tiles;
    }

    /** Whether the tile is for the light of the sky. */
    boolean isSky(int tile) {
        return tile >= this.blockTiles;
    }

    /** Of a solved job. */
    SectionLight light(int tile) {
        return Objects.requireNonNull(this.light[tile], "a tile has no light");
    }

    /** Light thread, once the light of its blocks is visible, whoever computed it. */
    void finish() {
        this.finished.complete(null);
    }

    boolean isFinished() {
        return this.finished.isDone();
    }

    CompletableFuture<@Nullable Void> finished() {
        return this.finished;
    }

    @Override
    public @Nullable LightSection section(int sectionX, int sectionY, int sectionZ) {
        return this.inputs.get(SectionPos.asLong(sectionX, sectionY, sectionZ));
    }

    @Override
    public @Nullable SkySources sky(int chunkX, int chunkZ) {
        return this.skies.get(ChunkPos.pack(chunkX, chunkZ));
    }
}
