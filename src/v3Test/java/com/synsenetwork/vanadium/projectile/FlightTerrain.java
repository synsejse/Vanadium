package com.synsenetwork.vanadium.projectile;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/** The same blocks for a turn and for vanilla's own search: air where nothing was placed. */
final class FlightTerrain implements TerrainView, BlockGetter {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** The real blocks, which need the registries. */
    static final ArrowPaths PATHS = ArrowPaths.ofRegisteredBlocks();

    private static final int MIN_Y = -64;
    private static final int HEIGHT = 384;

    private final Map<SectionPos, TerrainSection> sections = new HashMap<>();

    /** Is not there, or null if everything is. */
    private @Nullable SectionPos missing;

    /** Returns itself. */
    FlightTerrain place(BlockPos pos, BlockState state) {
        return this.place(pos, state, ShapeDependence.NONE);
    }

    FlightTerrain place(BlockPos pos, BlockState state, ShapeDependence dependence) {
        CollisionShape shape = CollisionShape.of(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        SectionPos section = SectionPos.of(pos);
        this.sections.put(section, this.at(section).withBlock(pos.getX(), pos.getY(), pos.getZ(),
                new TerrainBlock(Block.getId(state), shape, dependence)));
        return this;
    }

    void takeAway(SectionPos section) {
        this.missing = section;
    }

    private TerrainSection at(SectionPos section) {
        TerrainSection placed = this.sections.get(section);
        return placed == null ? TerrainSection.air(section.x(), section.y(), section.z()) : placed;
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        SectionPos section = SectionPos.of(sectionX, sectionY, sectionZ);
        return section.equals(this.missing) ? null : this.at(section);
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return Block.stateById(this.at(SectionPos.of(pos)).stateId(pos.getX(), pos.getY(), pos.getZ()));
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return this.getBlockState(pos).getFluidState();
    }

    @Override
    public int getHeight() {
        return HEIGHT;
    }

    @Override
    public int getMinY() {
        return MIN_Y;
    }
}
