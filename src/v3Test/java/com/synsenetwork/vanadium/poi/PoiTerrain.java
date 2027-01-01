package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stone below y = 0 with single blocks changed, of which a part can be missing. Made without Minecraft's registries:
 * the block state ids are the indices of {@link #TABLE}.
 */
final class PoiTerrain {
    static final TerrainBlock AIR = TerrainBlock.AIR;
    static final TerrainBlock STONE = new TerrainBlock(1, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);
    static final TerrainBlock FENCE = new TerrainBlock(2, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);
    static final TerrainBlock WOODEN_DOOR = new TerrainBlock(3, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);

    static final WalkTable TABLE = new WalkTable(
            new PathType[] {PathType.OPEN, PathType.BLOCKED, PathType.FENCE, PathType.DOOR_WOOD_CLOSED},
            new double[][] {
                    {},
                    {0.0, 0.0, 0.0, 1.0, 1.0, 1.0},
                    {0.375, 0.0, 0.375, 0.625, 1.5, 0.625},
                    {0.0, 0.0, 0.0, 0.1875, 1.0, 1.0}
            },
            new boolean[] {false, false, false, false},
            new boolean[] {false, true, true, true});

    private static final int CHUNK_RADIUS = 4;
    private static final int GROUND_SECTION_Y = -1;

    private final Map<SectionPos, TerrainSection> sections = new ConcurrentHashMap<>();

    /** Sections from this x coordinate on are missing. */
    private volatile int missingFromSectionX = Integer.MAX_VALUE;

    /** Who last asked for a missing one. */
    private volatile @Nullable TurnHandle waiting;

    void put(BlockPos pos, TerrainBlock block) {
        this.sections.compute(SectionPos.of(pos), (section, known) ->
                (known == null ? create(section) : known).withBlock(pos.getX(), pos.getY(), pos.getZ(), block));
    }

    /** A square of walls around a block, whose lowest blocks are as high as that block. */
    void putWalls(BlockPos middle, int radius, int height, TerrainBlock block) {
        for (BlockPos pos : BlockPos.betweenClosed(middle.offset(-radius, 0, -radius),
                middle.offset(radius, height - 1, radius))) {
            if (Math.abs(pos.getX() - middle.getX()) == radius || Math.abs(pos.getZ() - middle.getZ()) == radius) {
                this.put(pos.immutable(), block);
            }
        }
    }

    void setMissingFrom(int sectionX) {
        this.missingFromSectionX = sectionX;
    }

    @Nullable TurnHandle waiting() {
        return this.waiting;
    }

    /** @param owner null for whoever doesn't wait for what is missing */
    TerrainView view(@Nullable TurnHandle owner) {
        return (sectionX, sectionY, sectionZ) -> {
            if (sectionX >= this.missingFromSectionX) {
                this.waiting = owner;
                return null;
            }
            return this.sections.computeIfAbsent(SectionPos.of(sectionX, sectionY, sectionZ), PoiTerrain::create);
        };
    }

    /** With the uppermost layer of stone, which is as deep as anything here looks. */
    private static TerrainSection create(SectionPos pos) {
        TerrainSection section = TerrainSection.air(pos.x(), pos.y(), pos.z());
        if (pos.y() != GROUND_SECTION_Y) {
            return section;
        }
        for (int x = pos.minBlockX(); x <= pos.maxBlockX(); x++) {
            for (int z = pos.minBlockZ(); z <= pos.maxBlockZ(); z++) {
                section = section.withBlock(x, -1, z, STONE);
            }
        }
        return section;
    }

    /** With all chunks loaded that a test gets to. */
    static WalkSteps steps(Walker walker) {
        LongSet loaded = new LongOpenHashSet();
        for (int x = -CHUNK_RADIUS; x <= CHUNK_RADIUS; x++) {
            for (int z = -CHUNK_RADIUS; z <= CHUNK_RADIUS; z++) {
                loaded.add(ChunkPos.pack(x, z));
            }
        }
        return new WalkSteps(TABLE, walker, loaded);
    }

    /** A grown villager that stands in the middle of a block. */
    static Walker villagerAt(BlockPos pos) {
        PathType[] types = PathType.values();
        float[] costs = new float[types.length];
        for (PathType type : types) {
            costs[type.ordinal()] = type.getMalus();
        }
        return new Walker(Vec3.atBottomCenterOf(pos), 0.6F, 1.95F, 0.6F, 3, true, false, -64, 48.0F, 768, costs);
    }
}
