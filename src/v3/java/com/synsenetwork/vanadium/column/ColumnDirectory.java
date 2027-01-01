package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.column.PublishedColumns.PlacedBlock;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The terrain of one dimension that turns can read: immutable copies of the sections that somebody needed, for as long
 * as their chunks are loaded. It never loads or generates a chunk.
 *
 * <p>A turn reads through a {@link #view}, and asks for what is missing by reading it. The host, which is the server
 * thread, copies it in {@link #pump} and keeps the copies as the world is: it has to report every block that changes to
 * {@link #update} and every chunk that goes to {@link #unload}. One per level, which closes it after the last turn.
 *
 * <p>Its {@link Publications} must allow plans of {@value #MAX_CHANGES} changes. A reader's plan needs room for each
 * section that it reads and each column that they are in.
 */
public final class ColumnDirectory implements AutoCloseable {
    private static final Direction[] DIRECTIONS = Direction.values();

    /** A block with its neighbours lies in four sections at most, and is published at once. */
    private static final int MAX_CHANGES = 4;

    /** How many sections can wait to be captured. Whoever finds no room asks again later. */
    private static final int MAX_REQUESTS = 4096;

    /** After this much time a pump ends with the section it is at. */
    private static final long PUMP_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    private final ServerLevel level;
    private final int dimension;
    private final int minSectionY;
    private final int maxSectionY;
    private final PublishedColumns columns;
    private final CaptureRequests requests = new CaptureRequests(MAX_REQUESTS);

    /** The chunks of the open columns, by packed position. Host. */
    private final Long2ObjectOpenHashMap<LevelChunk> chunks = new Long2ObjectOpenHashMap<>();

    /** Packed positions of chunks that came or went, and whose neighbours' shapes haven't been looked at. Host. */
    private final LongLinkedOpenHashSet changedChunks = new LongLinkedOpenHashSet();

    /** Host. */
    private boolean closed;

    /**
     * Server thread.
     *
     * @param dimension     the server's number for the level's dimension in its slots' keys
     * @param hostPublisher the server thread's own
     */
    public ColumnDirectory(ServerLevel level, int dimension, Publications publications, Publisher hostPublisher) {
        this.level = level;
        this.dimension = dimension;
        this.minSectionY = level.getMinSectionY();
        this.maxSectionY = level.getMaxSectionY();
        this.columns = new PublishedColumns(dimension, publications, hostPublisher);
    }

    public int dimension() {
        return this.dimension;
    }

    /**
     * Any thread. What a plan reads through the view it depends on, missing sections too: it is only published if all
     * of them are current then. Missing ones are asked for, but nobody is told when they are there. The view can be
     * kept as long as the plan, also after {@link Plan#clear}.
     */
    public TerrainView view(Plan plan) {
        return (sectionX, sectionY, sectionZ) -> this.read(plan, null, sectionX, sectionY, sectionZ);
    }

    /**
     * {@link #view(Plan)} for a turn that ends when terrain is missing: {@code owner} has another turn once a section
     * that it missed is there. While the chunk isn't loaded, it has one now and then to ask again.
     */
    public TerrainView view(Plan plan, TurnHandle owner) {
        return (sectionX, sectionY, sectionZ) -> this.read(plan, owner, sectionX, sectionY, sectionZ);
    }

    private @Nullable TerrainSection read(Plan plan, @Nullable TurnHandle owner,
                                          int sectionX, int sectionY, int sectionZ) {
        if (sectionY < this.minSectionY || sectionY > this.maxSectionY) {
            return TerrainSection.air(sectionX, sectionY, sectionZ);
        }

        TerrainSection section = this.columns.read(plan, sectionX, sectionY, sectionZ);
        if (section == null) {
            this.requests.request(SectionPos.asLong(sectionX, sectionY, sectionZ), owner);
        }
        return section;
    }

    /**
     * Host. Lets a loaded chunk's terrain be read, without copying any of it. {@link #pump} does that by itself once
     * somebody asks for one of its sections. Called for every chunk that loads, it also keeps the shapes of modded
     * blocks right that depend on a neighbour across the chunk border.
     */
    public void admit(LevelChunk chunk) {
        this.checkHost();
        if (chunk.getLevel() != this.level) {
            throw new IllegalArgumentException("Chunk " + chunk.getPos() + " belongs to another level");
        }
        long position = chunk.getPos().pack();
        LevelChunk present = this.chunks.get(position);
        if (this.closed || present == chunk) {
            return;
        }

        if (present != null) {
            this.unload(present);
        }
        this.columns.open(chunk.getPos().x(), chunk.getPos().z());
        this.chunks.put(position, chunk);
        this.changedChunks.add(position);
    }

    /**
     * Host. Asks for the sections that a box touches before anyone misses them, such as those around a mob that is
     * about to get its own turns. Only a hint: nothing happens where no chunk is loaded or too much is asked for.
     *
     * @param box in block coordinates, with room for what the mob can reach
     */
    public void prepare(AABB box) {
        this.checkHost();
        int firstY = Math.max(SectionPos.posToSectionCoord(box.minY), this.minSectionY);
        int lastY = Math.min(SectionPos.posToSectionCoord(box.maxY), this.maxSectionY);
        int lastX = SectionPos.posToSectionCoord(box.maxX);
        int lastZ = SectionPos.posToSectionCoord(box.maxZ);
        for (int x = SectionPos.posToSectionCoord(box.minX); x <= lastX; x++) {
            for (int z = SectionPos.posToSectionCoord(box.minZ); z <= lastZ; z++) {
                for (int y = firstY; y <= lastY; y++) {
                    if (!this.columns.isCaptured(x, y, z)
                            && !this.requests.request(SectionPos.asLong(x, y, z), null)) {
                        return;
                    }
                }
            }
        }
    }

    /**
     * Host, right after a block or the shape of its block entity changed in the world. Copies the block again, and
     * those beside it whose shape may depend on it, and publishes them together. Costs a few lookups where nothing is
     * captured.
     */
    public void update(BlockPos pos) {
        this.checkHost();
        if (this.closed) {
            return;
        }

        List<PlacedBlock> blocks = new ArrayList<>();
        LevelChunk chunk = this.capturedChunk(pos);
        if (chunk != null) {
            blocks.add(this.copy(chunk, pos));
        }
        BlockPos.MutableBlockPos neighbour = new BlockPos.MutableBlockPos();
        for (Direction direction : DIRECTIONS) {
            this.collectDynamic(neighbour.setWithOffset(pos, direction), blocks);
        }
        this.publish(blocks);
    }

    /**
     * Host, when a chunk goes. Every plan that depends on its terrain fails from now on. If the chunk is loaded again,
     * it begins a new life, and its sections are captured again.
     */
    public void unload(LevelChunk chunk) {
        this.checkHost();
        long position = chunk.getPos().pack();
        if (this.chunks.get(position) != chunk) {
            return;
        }

        this.chunks.remove(position);
        this.columns.close(chunk.getPos().x(), chunk.getPos().z());
        this.changedChunks.add(position);
    }

    /**
     * Host, once per tick or more often. Copies sections that were asked for, oldest first, for about two milliseconds,
     * and leaves the rest for the next call.
     */
    public void pump() {
        this.checkHost();
        if (this.closed) {
            return;
        }

        long deadline = System.nanoTime() + PUMP_NANOS;
        int changed = this.changedChunks.size();
        for (int i = 0; i < changed; i++) {
            this.updateBorders(this.changedChunks.removeFirstLong());
            if (System.nanoTime() - deadline >= 0) {
                break;
            }
        }
        this.requests.serve(this::capture, deadline);
    }

    /**
     * Host, after the last turn. Drops what is still asked for; the other methods do nothing after that. What is
     * published stays, as the server's other slots do. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.checkHost();
        this.closed = true;
        this.requests.close();
        this.chunks.clear();
        this.changedChunks.clear();
    }

    /** Publishes a section if its chunk is loaded, and returns whether it is published now. */
    private boolean capture(long section) {
        int sectionX = SectionPos.x(section);
        int sectionY = SectionPos.y(section);
        int sectionZ = SectionPos.z(section);
        if (this.columns.isCaptured(sectionX, sectionY, sectionZ)) {
            return true;
        }

        // A chunk that is about to unload is still right until then, though the level no longer gives it out.
        LevelChunk chunk = this.chunks.get(ChunkPos.pack(sectionX, sectionZ));
        if (chunk == null) {
            chunk = this.level.getChunkSource().getChunkNow(sectionX, sectionZ);
            if (chunk == null) {
                this.columns.forgetAbsent(sectionX, sectionZ);
                return false;
            }
            this.admit(chunk);
        }
        this.columns.install(TerrainSection.capture(this.level, chunk, sectionY));
        return true;
    }

    /**
     * Copies the blocks beside a chunk again that may have looked into it. Vanilla has none whose collision shape does,
     * so this nearly always ends at the palettes.
     */
    private void updateBorders(long changedChunk) {
        int chunkX = ChunkPos.getX(changedChunk);
        int chunkZ = ChunkPos.getZ(changedChunk);
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            int neighbourX = chunkX + direction.getStepX();
            int neighbourZ = chunkZ + direction.getStepZ();
            LevelChunk neighbour = this.chunks.get(ChunkPos.pack(neighbourX, neighbourZ));
            if (neighbour == null) {
                continue;
            }

            IntIterator sections = this.columns.capturedSections(neighbourX, neighbourZ).iterator();
            while (sections.hasNext()) {
                int sectionY = sections.nextInt();
                LevelChunkSection section = neighbour.getSection(neighbour.getSectionIndexFromSectionY(sectionY));
                if (!section.hasOnlyAir() && section.maybeHas(ColumnDirectory::hasDynamicShape)) {
                    this.updateBorder(neighbourX, sectionY, neighbourZ, direction);
                }
            }
        }
    }

    /** @param direction where the section lies from the chunk that changed */
    private void updateBorder(int sectionX, int sectionY, int sectionZ, Direction direction) {
        List<PlacedBlock> blocks = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int border = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 0 : SectionPos.SECTION_MASK;
        for (int y = 0; y < SectionPos.SECTION_SIZE; y++) {
            for (int along = 0; along < SectionPos.SECTION_SIZE; along++) {
                boolean acrossX = direction.getAxis() == Direction.Axis.X;
                pos.set(SectionPos.sectionToBlockCoord(sectionX, acrossX ? border : along),
                        SectionPos.sectionToBlockCoord(sectionY, y),
                        SectionPos.sectionToBlockCoord(sectionZ, acrossX ? along : border));
                this.collectDynamic(pos, blocks);
            }
        }
        this.publish(blocks);
    }

    /** Copies a block as it is now if it is captured and has a shape that isn't the same everywhere. */
    private void collectDynamic(BlockPos pos, List<PlacedBlock> blocks) {
        LevelChunk chunk = this.capturedChunk(pos);
        if (chunk != null && hasDynamicShape(chunk.getBlockState(pos))) {
            blocks.add(this.copy(chunk, pos));
        }
    }

    /** The chunk with the block, or null if its section isn't captured. */
    private @Nullable LevelChunk capturedChunk(BlockPos pos) {
        int chunkX = SectionPos.blockToSectionCoord(pos.getX());
        int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
        return this.columns.isCaptured(chunkX, SectionPos.blockToSectionCoord(pos.getY()), chunkZ)
                ? this.chunks.get(ChunkPos.pack(chunkX, chunkZ))
                : null;
    }

    private PlacedBlock copy(LevelChunk chunk, BlockPos pos) {
        return new PlacedBlock(pos.getX(), pos.getY(), pos.getZ(),
                TerrainBlock.capture(this.level, chunk, pos, chunk.getBlockState(pos)));
    }

    private void publish(List<PlacedBlock> blocks) {
        if (!blocks.isEmpty()) {
            this.columns.replace(blocks);
        }
    }

    private static boolean hasDynamicShape(BlockState state) {
        return state.getBlock().hasDynamicShape();
    }

    private void checkHost() {
        if (!this.level.getServer().isSameThread()) {
            throw new IllegalStateException("Only the server thread may do this, not "
                    + Thread.currentThread().getName());
        }
    }
}
