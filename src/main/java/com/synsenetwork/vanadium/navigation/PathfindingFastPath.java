package com.synsenetwork.vanadium.navigation;

import com.synsenetwork.vanadium.Vanadium;
import net.caffeinemc.mods.lithium.common.ai.pathing.BlockStatePathingCache;
import net.caffeinemc.mods.lithium.common.ai.pathing.PathNodeCache;
import net.fabricmc.fabric.api.registry.LandPathTypeRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.Map;

/**
 * What {@link WalkNodeEvaluator} finds out about a block, exactly as vanilla does but with less work. With Lithium's
 * {@code ai.pathing}, each block state knows its path type and what it makes of a block beside it, and each chunk
 * section knows whether one of its blocks is a danger to walk beside. Reading that straight from the region of the
 * search ({@link PathNavigationRegionAccess}) needs neither Fabric's registry of path types, as long as no mod uses it,
 * nor the level's path type cache, which all workers share. It also looks up a section only once for a block and the
 * one below it.
 */
public final class PathfindingFastPath {
    /** False if the server's owner has turned Lithium's {@code ai.pathing} off. */
    private static final boolean LITHIUM_PATHING =
            BlockStatePathingCache.class.isAssignableFrom(BlockBehaviour.BlockStateBase.class);

    /**
     * The blocks whose path type a mod decides, as Fabric's {@link LandPathTypeRegistry} keeps them. Null if this
     * version of it keeps them elsewhere: then every block may be one of them.
     */
    private static final @Nullable Map<?, ?> PATH_TYPES_OF_MODS = pathTypesOfMods();

    private PathfindingFastPath() {
    }

    /** {@code WalkNodeEvaluator.getPathTypeStatic}. */
    public static PathType getPathTypeStatic(PathfindingContext context, int x, int y, int z) {
        CollisionGetter level = context.level();
        if (!LITHIUM_PATHING || mayModsDecide() || !(level instanceof PathNavigationRegionAccess region)) {
            PathType type = context.getPathTypeFromState(x, y, z);
            if (type != PathType.OPEN || y < level.getMinY() + 1) {
                return type;
            }

            PathType above = typeAbove(context.getPathTypeFromState(x, y - 1, z));
            return above != null ? above : WalkNodeEvaluator.checkNeighbourBlocks(context, x, y, z, PathType.WALKABLE);
        }

        ChunkAccess chunk = region.vanadium$getChunkOrNull(x >> 4, z >> 4);
        if (chunk == null) {
            return PathType.OPEN;
        }

        LevelChunkSection section = sectionAt(region, chunk, y);
        PathType type = typeIn(section, context, x, y, z);
        if (type != PathType.OPEN || y < region.vanadium$minY() + 1) {
            return type;
        }

        LevelChunkSection sectionBelow = (y & 15) > 0 ? section : sectionAt(region, chunk, y - 1);
        PathType above = typeAbove(typeIn(sectionBelow, context, x, y - 1, z));
        return above != null ? above : typeBesideNeighbours(context, region, section, x, y, z);
    }

    /**
     * The path type of a block by its state alone, or null where that has to be asked of Fabric and vanilla: outside a
     * search's region, without Lithium's {@code ai.pathing} and for a block whose type a mod decides.
     */
    public static @Nullable PathType pathTypeFromState(CollisionGetter level, int x, int y, int z) {
        if (!LITHIUM_PATHING || !(level instanceof PathNavigationRegionAccess region)) {
            return null;
        }

        BlockState state = stateAt(region, x, y, z);
        if (mayModsDecide() && LandPathTypeRegistry.getPathTypeProvider(state.getBlock()) != null) {
            return null;
        }
        return ((BlockStatePathingCache) state).lithium$getPathNodeType();
    }

    /**
     * {@code WalkNodeEvaluator.getFloorLevel} during a search, whose level is a {@link PathNavigationRegionAccess}.
     *
     * @param floats whether water carries the mob
     * @param pos is overwritten
     */
    public static double floorLevel(CollisionGetter level, int x, int y, int z, boolean floats,
                                    BlockPos.MutableBlockPos pos) {
        PathNavigationRegionAccess region = (PathNavigationRegionAccess) level;
        ChunkAccess chunk = region.vanadium$getChunkOrNull(x >> 4, z >> 4);
        if (chunk == null) {
            return y - 1;
        }

        LevelChunkSection section = sectionAt(region, chunk, y);
        if (floats) {
            FluidState fluid = stateIn(section, x, y, z).getFluidState();
            if (!fluid.isEmpty() && fluid.is(FluidTags.ENTITY_FLOATABLE)) {
                return y + 0.5;
            }
        }

        LevelChunkSection sectionBelow = (y & 15) > 0 ? section : sectionAt(region, chunk, y - 1);
        BlockState below = stateIn(sectionBelow, x, y - 1, z);
        if (below.isAir()) {
            return y - 1;
        }

        VoxelShape shape = below.getCollisionShape(level, pos.set(x, y - 1, z));
        if (shape == Shapes.block()) {
            return y;
        }
        return y - 1 + (shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y));
    }

    private static @Nullable Map<?, ?> pathTypesOfMods() {
        try {
            Field field = LandPathTypeRegistry.class.getDeclaredField("PATH_TYPES");
            field.setAccessible(true);
            return (Map<?, ?>) field.get(null);
        } catch (ReflectiveOperationException | ClassCastException e) {
            Vanadium.LOGGER.warn("Mobs look for their paths more slowly with this version of Fabric API, because "
                    + "Vanadium cannot see in it whether another mod changes path types", e);
            return null;
        }
    }

    private static boolean mayModsDecide() {
        return PATH_TYPES_OF_MODS == null || !PATH_TYPES_OF_MODS.isEmpty();
    }

    /** The section of a block, or null if the block is above or below the level. */
    private static @Nullable LevelChunkSection sectionAt(PathNavigationRegionAccess region, ChunkAccess chunk, int y) {
        if (y < region.vanadium$minY() || y > region.vanadium$maxY()) {
            return null;
        }
        return chunk.getSection((y >> 4) - region.vanadium$minSectionY());
    }

    /** Air outside of the region, too. */
    private static BlockState stateAt(PathNavigationRegionAccess region, int x, int y, int z) {
        ChunkAccess chunk = region.vanadium$getChunkOrNull(x >> 4, z >> 4);
        return stateIn(chunk != null ? sectionAt(region, chunk, y) : null, x, y, z);
    }

    private static BlockState stateIn(@Nullable LevelChunkSection section, int x, int y, int z) {
        if (section == null || section.hasOnlyAir()) {
            return Blocks.AIR.defaultBlockState();
        }
        return section.getBlockState(x & 15, y & 15, z & 15);
    }

    private static PathType typeIn(@Nullable LevelChunkSection section, PathfindingContext context,
                                   int x, int y, int z) {
        PathType type = ((BlockStatePathingCache) stateIn(section, x, y, z)).lithium$getPathNodeType();
        return type != null ? type : context.getPathTypeFromState(x, y, z);
    }

    /** The path type of an open block by the type of the one below it, or null if its neighbours decide. */
    private static @Nullable PathType typeAbove(PathType below) {
        return switch (below) {
            case OPEN, WATER, LAVA, WALKABLE -> PathType.OPEN;
            case FIRE, DAMAGING, STICKY_HONEY, DAMAGE_CAUTIOUS -> below;
            case POWDER_SNOW -> PathType.ON_TOP_OF_POWDER_SNOW;
            case TRAPDOOR -> PathType.ON_TOP_OF_TRAPDOOR;
            default -> null;
        };
    }

    /**
     * {@code WalkNodeEvaluator.checkNeighbourBlocks} for a walkable block: its type is what the first danger beside it
     * makes of it.
     *
     * @param section the block's own
     */
    private static PathType typeBesideNeighbours(PathfindingContext context, PathNavigationRegionAccess region,
                                                 @Nullable LevelChunkSection section, int x, int y, int z) {
        int localX = x & 15;
        int localY = y & 15;
        int localZ = z & 15;
        boolean inSection = localX > 0 && localX < 15 && localY > 0 && localY < 15 && localZ > 0 && localZ < 15;
        if (inSection ? section == null || PathNodeCache.isSectionSafeAsNeighbor(section)
                : areSectionsSafe(region, x, y, z)) {
            return PathType.WALKABLE;
        }

        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }

                    BlockState state = inSection
                            ? section.getBlockState(localX + dx, localY + dy, localZ + dz)
                            : stateAt(region, x + dx, y + dy, z + dz);
                    if (state.isAir()) {
                        continue;
                    }

                    PathType type = typeBeside(state, context, x + dx, y + dy, z + dz);
                    if (type != PathType.OPEN) {
                        return type;
                    }
                }
            }
        }
        return PathType.WALKABLE;
    }

    /** Whether none of the sections around a block holds a danger to walk beside. */
    private static boolean areSectionsSafe(PathNavigationRegionAccess region, int x, int y, int z) {
        int lowest = ((y - 1) >> 4) - region.vanadium$minSectionY();
        int highest = ((y + 1) >> 4) - region.vanadium$minSectionY();
        for (int chunkX = (x - 1) >> 4; chunkX <= (x + 1) >> 4; chunkX++) {
            for (int chunkZ = (z - 1) >> 4; chunkZ <= (z + 1) >> 4; chunkZ++) {
                ChunkAccess chunk = region.vanadium$getChunkOrNull(chunkX, chunkZ);
                if (chunk == null) {
                    continue;
                }

                LevelChunkSection[] sections = chunk.getSections();
                for (int i = Math.max(lowest, 0); i <= highest && i < sections.length; i++) {
                    if (!PathNodeCache.isSectionSafeAsNeighbor(sections[i])) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** What the block at a position makes of a walkable one beside it: {@link PathType#OPEN} if nothing. */
    private static PathType typeBeside(BlockState state, PathfindingContext context, int x, int y, int z) {
        PathType known = PathNodeCache.getNeighborPathNodeType(state);
        if (known != null) {
            return known;
        }

        return switch (context.getPathTypeFromState(x, y, z)) {
            case DAMAGING -> PathType.DAMAGING_IN_NEIGHBOR;
            case FIRE, LAVA -> PathType.FIRE_IN_NEIGHBOR;
            case WATER -> PathType.WATER_BORDER;
            case DAMAGE_CAUTIOUS -> PathType.DAMAGE_CAUTIOUS;
            default -> PathType.OPEN;
        };
    }
}
