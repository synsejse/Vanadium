package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sections for the tests of blasts, of air where nothing was placed. Notes each section that it is asked for. Any
 * thread may read it once it is filled.
 */
final class BlastTerrain implements TerrainView {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** The real blocks, which need the registries. */
    static final BlastMaterials MATERIALS = BlastMaterials.ofRegisteredBlocks();

    static final int MIN_Y = -64;
    static final int MAX_Y = 319;

    private final Map<SectionPos, TerrainSection> sections = new HashMap<>();

    /** Is not there, or null if everything is. */
    private @Nullable SectionPos missing;
    private final List<SectionPos> asked = Collections.synchronizedList(new ArrayList<>());

    static BlastRays rays() {
        return new BlastRays(MATERIALS, MIN_Y, MAX_Y);
    }

    void place(BlockPos pos, BlockState state) {
        SectionPos section = SectionPos.of(pos);
        this.sections.put(section, this.at(section).withBlock(pos.getX(), pos.getY(), pos.getZ(),
                new TerrainBlock(Block.getId(state), CollisionShape.EMPTY, ShapeDependence.NONE)));
    }

    BlockState state(BlockPos pos) {
        return pos.getY() < MIN_Y || pos.getY() > MAX_Y
                ? Blocks.VOID_AIR.defaultBlockState()
                : Block.stateById(this.at(SectionPos.of(pos)).stateId(pos.getX(), pos.getY(), pos.getZ()));
    }

    void takeAway(SectionPos section) {
        this.missing = section;
    }

    List<SectionPos> asked() {
        return this.asked;
    }

    private TerrainSection at(SectionPos section) {
        TerrainSection placed = this.sections.get(section);
        return placed == null ? TerrainSection.air(section.x(), section.y(), section.z()) : placed;
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        SectionPos section = SectionPos.of(sectionX, sectionY, sectionZ);
        this.asked.add(section);
        return section.equals(this.missing) ? null : this.at(section);
    }
}
