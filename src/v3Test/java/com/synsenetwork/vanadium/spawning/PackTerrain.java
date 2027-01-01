package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Air with layers of one block each, the same wherever one looks. Made without Minecraft's registries. Any thread. */
final class PackTerrain implements TerrainView {
    static final TerrainBlock STONE = new TerrainBlock(1, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);

    /** Neither holds a monster nor has room for one. */
    static final TerrainBlock WATER = new TerrainBlock(2, CollisionShape.EMPTY, ShapeDependence.NONE);

    /** Of air, stone and water, by the ids above. */
    static final SpawnMaterials MATERIALS =
            new SpawnMaterials(new boolean[] {false, true, false}, new boolean[] {true, false, false});

    /** What is at one height. */
    record Layer(int y, TerrainBlock block) {
    }

    private final Layer[] layers;

    /** A section with this coordinate along x is missing, or none. */
    private final @Nullable Integer missingX;

    private final Map<SectionPos, TerrainSection> sections = new ConcurrentHashMap<>();

    private PackTerrain(@Nullable Integer missingX, Layer... layers) {
        this.missingX = missingX;
        this.layers = layers;
    }

    static PackTerrain of(Layer... layers) {
        return new PackTerrain(null, layers);
    }

    /** Ground up to y = -1. */
    static PackTerrain ground() {
        return of(new Layer(-1, STONE));
    }

    /** {@link #ground} without the sections that have this coordinate along x. */
    static PackTerrain groundWithout(int sectionX) {
        return new PackTerrain(sectionX, new Layer(-1, STONE));
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        if (this.missingX != null && this.missingX == sectionX) {
            return null;
        }
        return this.sections.computeIfAbsent(SectionPos.of(sectionX, sectionY, sectionZ), this::create);
    }

    private TerrainSection create(SectionPos pos) {
        TerrainSection section = TerrainSection.air(pos.x(), pos.y(), pos.z());
        for (Layer layer : this.layers) {
            if (SectionPos.blockToSectionCoord(layer.y()) == pos.y()) {
                section = fill(section, layer);
            }
        }
        return section;
    }

    private static TerrainSection fill(TerrainSection section, Layer layer) {
        int minX = SectionPos.sectionToBlockCoord(section.sectionX());
        int minZ = SectionPos.sectionToBlockCoord(section.sectionZ());
        TerrainSection filled = section;
        for (int x = minX; x < minX + SectionPos.SECTION_SIZE; x++) {
            for (int z = minZ; z < minZ + SectionPos.SECTION_SIZE; z++) {
                filled = filled.withBlock(x, layer.y(), z, layer.block());
            }
        }
        return filled;
    }
}
