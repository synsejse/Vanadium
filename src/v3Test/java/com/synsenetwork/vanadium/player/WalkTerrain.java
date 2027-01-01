package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.shapes.Shapes;
import org.jspecify.annotations.Nullable;

import java.util.BitSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A floor of stone below y = 0 around the origin, with single blocks changed. Made without Minecraft's registries. */
final class WalkTerrain implements TerrainView {
    static final TerrainBlock STONE = new TerrainBlock(1, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);
    static final TerrainBlock SLAB = new TerrainBlock(2,
            CollisionShape.of(Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0)), ShapeDependence.NONE);
    static final TerrainBlock FENCE = new TerrainBlock(3,
            CollisionShape.of(Shapes.box(0.375, 0.0, 0.375, 0.625, 1.5, 0.625)), ShapeDependence.NONE);
    static final TerrainBlock WATER = new TerrainBlock(4, CollisionShape.EMPTY, ShapeDependence.FLUID_WALKERS);

    /** Without a shape at the moment, but that can change. */
    static final TerrainBlock MOVING = new TerrainBlock(5, CollisionShape.EMPTY, ShapeDependence.NONE);

    /** A slab with water in it. Its id says so, as its shape doesn't. */
    static final TerrainBlock WET_SLAB = new TerrainBlock(8, SLAB.shape(), ShapeDependence.NONE);

    /** In sections to each side. */
    private static final int RADIUS = 2;

    private final Map<SectionPos, TerrainSection> sections = new ConcurrentHashMap<>();

    WalkTerrain() {
        for (int x = -RADIUS; x < RADIUS; x++) {
            for (int z = -RADIUS; z < RADIUS; z++) {
                this.sections.put(SectionPos.of(x, 0, z), TerrainSection.air(x, 0, z));
                this.sections.put(SectionPos.of(x, -1, z), floor(SectionPos.of(x, -1, z)));
            }
        }
    }

    /** For a {@link MoveSolver}: the ids above whose shape can change or that have a fluid in them. */
    static WalkedBlocks blocks() {
        BitSet changing = new BitSet();
        changing.set(MOVING.stateId());
        BitSet fluids = new BitSet();
        fluids.set(WATER.stateId());
        fluids.set(WET_SLAB.stateId());
        return new WalkedBlocks(changing, fluids);
    }

    private static TerrainSection floor(SectionPos pos) {
        TerrainSection section = TerrainSection.air(pos.x(), pos.y(), pos.z());
        for (int x = pos.minBlockX(); x <= pos.maxBlockX(); x++) {
            for (int z = pos.minBlockZ(); z <= pos.maxBlockZ(); z++) {
                section = section.withBlock(x, -1, z, STONE);
            }
        }
        return section;
    }

    void put(int x, int y, int z, TerrainBlock block) {
        this.sections.computeIfPresent(SectionPos.of(SectionPos.blockToSectionCoord(x),
                        SectionPos.blockToSectionCoord(y), SectionPos.blockToSectionCoord(z)),
                (_, section) -> section.withBlock(x, y, z, block));
    }

    /** Returns what was there, for {@link #add}. */
    @Nullable TerrainSection remove(int sectionX, int sectionY, int sectionZ) {
        return this.sections.remove(SectionPos.of(sectionX, sectionY, sectionZ));
    }

    void add(TerrainSection section) {
        this.sections.put(SectionPos.of(section.sectionX(), section.sectionY(), section.sectionZ()), section);
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        return this.sections.get(SectionPos.of(sectionX, sectionY, sectionZ));
    }
}
