package com.synsenetwork.vanadium.travel;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * The live level on the other side of a portal: finds vanilla's portals in it, and builds new ones as vanilla does
 * ({@code PortalForcer}). Server thread.
 */
final class LiveArrivals implements ArrivalHost {
    /** How far from an exit a portal counts, in blocks along x and z. */
    private static final int NETHER_DISTANCE = 16;
    private static final int OTHER_DISTANCE = 128;

    /** In chunks. Enough for a new portal near an exit, and for the widest opening around a block of a portal. */
    private static final int SURROUNDINGS_RADIUS = 2;

    /** Vanilla's for the blocks of an opening: the clients get them, and the frame needn't be complete yet. */
    private static final int OPENING_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private final ServerLevel level;
    private final int distance;
    private final int reachRadius;

    /**
     * Packed positions of chunks whose points of interest have been loaded and compared with their blocks. Vanilla
     * keeps those in memory until the level closes, and so remembers the same.
     */
    private final LongOpenHashSet knownChunks = new LongOpenHashSet();

    LiveArrivals(ServerLevel level) {
        this.level = level;
        this.distance = level.dimension() == Level.NETHER ? NETHER_DISTANCE : OTHER_DISTANCE;
        this.reachRadius = this.distance / SectionPos.SECTION_SIZE;
    }

    ServerLevel level() {
        return this.level;
    }

    @Override
    public ChunkLoad loadReach(BlockPos exit) {
        ChunkPos center = ChunkPos.containing(exit);
        List<ChunkPos> unknown = ChunkPos.rangeClosed(center, this.reachRadius)
                .filter(pos -> !this.knownChunks.contains(pos.pack())).toList();
        // At this status vanilla has read the chunk's points of interest as well, and added those that lacked.
        return new LiveChunkLoad(this.level.getChunkSource(), center, this.reachRadius, ChunkStatus.EMPTY, unknown);
    }

    @Override
    public ChunkLoad loadSurroundings(BlockPos center) {
        ChunkPos middle = ChunkPos.containing(center);
        return new LiveChunkLoad(this.level.getChunkSource(), middle, SURROUNDINGS_RADIUS, ChunkStatus.FULL,
                ChunkPos.rangeClosed(middle, SURROUNDINGS_RADIUS).toList());
    }

    /**
     * Not with vanilla's method: that one waits for chunks, and reads the points of interest of another ring of them,
     * none of which can be near enough.
     */
    @Override
    public @Nullable BlockPos closestPortal(BlockPos exit, Set<BlockPos> refused) {
        PoiManager points = this.level.getPoiManager();
        WorldBorder border = this.level.getWorldBorder();
        BlockPos closest = null;
        double closestDistance = Double.POSITIVE_INFINITY;
        for (ChunkPos pos : ChunkPos.rangeClosed(ChunkPos.containing(exit), this.reachRadius).toList()) {
            this.knownChunks.add(pos.pack());
            List<BlockPos> portals = points.getInChunk(type -> type.is(PoiTypes.NETHER_PORTAL), pos,
                    PoiManager.Occupancy.ANY).map(PoiRecord::getPos).toList();
            for (BlockPos portal : portals) {
                if (Math.abs(portal.getX() - exit.getX()) > this.distance
                        || Math.abs(portal.getZ() - exit.getZ()) > this.distance
                        || !border.isWithinBounds(portal) || refused.contains(portal)) {
                    continue;
                }

                double portalDistance = portal.distSqr(exit);
                if (closest == null || portalDistance < closestDistance
                        || portalDistance == closestDistance && portal.getY() < closest.getY()) {
                    closest = portal;
                    closestDistance = portalDistance;
                }
            }
        }
        return closest;
    }

    @Override
    public boolean isPortal(BlockPos pos) {
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()));
        return chunk != null && this.level.getWorldBorder().isWithinBounds(pos)
                && chunk.getBlockState(pos).is(Blocks.NETHER_PORTAL);
    }

    @Override
    public boolean isInReach(BlockPos exit) {
        return SiteBounds.of(this.level.getWorldBorder()).reaches(exit);
    }

    @Override
    public SiteCapture capture(BlockPos exit) {
        return new LiveSiteCapture(this.level, exit);
    }

    @Override
    public boolean isUnchanged(PortalSite site, SiteTerrain terrain) {
        return terrain.covers(site.corner()) && site.isAllowed(SiteBounds.of(this.level.getWorldBorder()))
                && terrain.matches(site, this.level::getBlockState);
    }

    /** Once {@link #isUnchanged} says so. The blocks and points of interest are in the level's next save. */
    void build(PortalSite site) {
        Direction across = site.across();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        if (site.room() == PortalSite.Room.NONE) {
            this.clear(site, across);
        }

        for (int width = -1; width <= PortalSite.WIDTH; width++) {
            for (int height = -1; height <= PortalSite.HEIGHT; height++) {
                if (width == -1 || width == PortalSite.WIDTH || height == -1 || height == PortalSite.HEIGHT) {
                    pos.set(site.corner()).move(across, width).move(Direction.UP, height);
                    this.level.setBlockAndUpdate(pos, Blocks.OBSIDIAN.defaultBlockState());
                }
            }
        }

        BlockState opening = Blocks.NETHER_PORTAL.defaultBlockState().setValue(NetherPortalBlock.AXIS, site.axis());
        for (int width = 0; width < PortalSite.WIDTH; width++) {
            for (int height = 0; height < PortalSite.HEIGHT; height++) {
                pos.set(site.corner()).move(across, width).move(Direction.UP, height);
                this.level.setBlock(pos, opening, OPENING_FLAGS);
            }
        }
    }

    /** Makes room for the opening and both of its sides, and a floor below. */
    private void clear(PortalSite site, Direction across) {
        Direction aside = across.getClockWise();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int depth = -1; depth <= 1; depth++) {
            for (int width = 0; width < PortalSite.WIDTH; width++) {
                for (int height = -1; height < PortalSite.HEIGHT; height++) {
                    pos.set(site.corner()).move(across, width).move(aside, depth).move(Direction.UP, height);
                    this.level.setBlockAndUpdate(pos, (height < 0 ? Blocks.OBSIDIAN : Blocks.AIR).defaultBlockState());
                }
            }
        }
    }
}
